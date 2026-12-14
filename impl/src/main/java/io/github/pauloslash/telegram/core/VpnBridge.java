package io.github.pauloslash.telegram.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A password-less HTTP proxy on 127.0.0.1 in front of the real one (Vpn): the plugin's connections
 * use it as a plain HTTP proxy, and it reaches the sites through the real proxy (HTTP, with its
 * login also for HTTPS, or SOCKS5 with its login), the names resolved by the proxy. Java's own
 * proxy support does not send an HTTP proxy's login for HTTPS, and SOCKS5 logins depend on the
 * Android version: here both work the same everywhere.
 */
final class VpnBridge {
    /** Hears whether the proxy itself answers (not the sites behind it). */
    interface Health {
        void up();

        void down(String why);
    }

    private final boolean http;
    private final String host;
    private final int port;
    private final String user;
    private final String pass;
    private ServerSocket server;
    private final Health health;

    VpnBridge(final boolean http, final String host, final int port, final String user, final String pass,
              final Health health) {
        this.health = health;
        this.http = http;
        this.host = host;
        this.port = port;
        this.user = user;
        this.pass = pass;
    }

    /** The port of the bridge (started on first use). */
    synchronized int port() throws IOException {
        if (server != null && !server.isClosed()) {
            return server.getLocalPort();
        }
        final ServerSocket s = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        server = s;
        final Thread t = new Thread(() -> {
            while (!s.isClosed()) {
                final Socket c;
                try {
                    c = s.accept();
                } catch (final IOException e) {
                    break;
                }
                final Thread h = new Thread(() -> handle(c), "extsmith-vpn-bridge");
                h.setDaemon(true);
                h.start();
            }
        }, "extsmith-vpn-bridge-accept");
        t.setDaemon(true);
        t.start();
        return s.getLocalPort();
    }

    synchronized void close() {
        if (server != null) {
            try {
                server.close();
            } catch (final IOException ignored) {
                // already closed
            }
        }
    }

    private void handle(final Socket c) {
        Socket up = null;
        try {
            c.setSoTimeout(120_000);
            final InputStream in = new BufferedInputStream(c.getInputStream());
            final OutputStream out = c.getOutputStream();
            final List<String> head = new ArrayList<>();
            for (String l = line(in); l != null && !l.isEmpty(); l = line(in)) {
                head.add(l);
            }
            if (head.isEmpty()) {
                return;
            }
            final String[] first = head.get(0).split(" ");
            if (first.length < 3) {
                return;
            }
            if ("CONNECT".equalsIgnoreCase(first[0])) {
                final int i = first[1].lastIndexOf(':');
                final String h = first[1].substring(0, i).replace("[", "").replace("]", "");
                final int p = Integer.parseInt(first[1].substring(i + 1));
                try {
                    up = tunnel(h, p);
                } catch (final IOException e) {
                    out.write(("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    return;
                }
                out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            } else {
                // A plain http:// request (absolute URI): one per connection
                final URI u = URI.create(first[1]);
                final String h = u.getHost();
                final int p = u.getPort() < 0 ? 80 : u.getPort();
                final StringBuilder sb = new StringBuilder();
                try {
                    up = http ? reach() : tunnel(h, p);
                    if (http) {
                        health.up();
                    }
                } catch (final IOException e) {
                    // The proxy could not be reached: the reason, not a connection just closed
                    final byte[] msg = ("VPN: " + e.getMessage()).getBytes(StandardCharsets.UTF_8);
                    out.write(("HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain\r\nContent-Length: " + msg.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(msg);
                    out.flush();
                    return;
                }
                if (http) {
                    sb.append(head.get(0)).append("\r\n");
                    if (!user.isEmpty()) {
                        sb.append("Proxy-Authorization: ").append(basic()).append("\r\n");
                    }
                } else {
                    final String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
                    sb.append(first[0]).append(' ').append(path).append(u.getRawQuery() != null ? "?" + u.getRawQuery() : "")
                            .append(' ').append(first[2]).append("\r\n");
                }
                for (int i = 1; i < head.size(); i++) {
                    final String k = head.get(i).split(":", 2)[0].trim().toLowerCase(Locale.ROOT);
                    if (!k.startsWith("proxy-") && !"connection".equals(k)) {
                        sb.append(head.get(i)).append("\r\n");
                    }
                }
                sb.append("Connection: close\r\n\r\n");
                up.getOutputStream().write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                up.getOutputStream().flush();
            }
            final Socket upstream = up;
            final Thread back = new Thread(() -> copy(upstream, c), "extsmith-vpn-bridge-back");
            back.setDaemon(true);
            back.start();
            copy(in, upstream);
        } catch (final IOException | RuntimeException ignored) {
            // a connection closed or refused: the client sees it closed
        } finally {
            closeQuietly(c);
            if (up != null) {
                closeQuietly(up);
            }
        }
    }

    private void copy(final Socket from, final Socket to) {
        try {
            final InputStream in = from.getInputStream();
            final OutputStream out = to.getOutputStream();
            final byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (final IOException ignored) {
            // closed
        } finally {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static void copy(final InputStream in, final Socket to) {
        try {
            final OutputStream out = to.getOutputStream();
            final byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (final IOException ignored) {
            // closed
        }
    }

    private static void closeQuietly(final Socket s) {
        try {
            s.close();
        } catch (final IOException ignored) {
            // already closed
        }
    }

    private Socket open() throws IOException {
        final Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 15_000);
        s.setSoTimeout(120_000);
        return s;
    }

    /** A connection to the proxy itself: down when it cannot be reached. */
    private Socket reach() throws IOException {
        try {
            return open();
        } catch (final IOException e) {
            health.down(String.valueOf(e.getMessage()));
            throw e;
        }
    }

    private String basic() {
        // Base64 by hand: java.util.Base64 needs Android 8, android.util.Base64 is not on JVM hosts
        final byte[] b = (user + ":" + pass).getBytes(StandardCharsets.UTF_8);
        final String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        final StringBuilder sb = new StringBuilder("Basic ");
        for (int i = 0; i < b.length; i += 3) {
            final int n = (b[i] & 0xff) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xff) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 0xff : 0);
            sb.append(abc.charAt(n >> 18 & 63)).append(abc.charAt(n >> 12 & 63))
                    .append(i + 1 < b.length ? abc.charAt(n >> 6 & 63) : '=').append(i + 2 < b.length ? abc.charAt(n & 63) : '=');
        }
        return sb.toString();
    }

    /** A connection to [h]:[p] through the real proxy. */
    private Socket tunnel(final String h, final int p) throws IOException {
        final Socket s = reach();
        boolean reached = false;
        try {
            final InputStream in = new BufferedInputStream(s.getInputStream());
            final OutputStream out = s.getOutputStream();
            if (http) {
                final String target = (h.contains(":") ? "[" + h + "]" : h) + ":" + p;
                out.write(("CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n"
                        + (user.isEmpty() ? "" : "Proxy-Authorization: " + basic() + "\r\n") + "\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                final String status = line(in);
                for (String l = line(in); l != null && !l.isEmpty(); l = line(in)) {
                    // the proxy's headers
                }
                // It answered (a refused login is the proxy's fault, a refused site is not)
                reached = status != null && !status.contains(" 407");
                if (reached) {
                    health.up();
                }
                if (status == null || status.split(" ").length < 2 || !status.split(" ")[1].startsWith("2")) {
                    throw new IOException("Proxy: " + status);
                }
                if (in.available() > 0) {
                    throw new IOException("Proxy: unexpected data");
                }
                return s;
            }
            // SOCKS5 (RFC 1928 / 1929): the name resolved by the proxy
            out.write(user.isEmpty() ? new byte[] {5, 1, 0} : new byte[] {5, 2, 0, 2});
            out.flush();
            final int[] m = {read(in), read(in)};
            if (m[0] != 5 || m[1] == 0xff) {
                throw new IOException("SOCKS5: no accepted login method");
            }
            if (m[1] == 2) {
                final byte[] u = user.getBytes(StandardCharsets.UTF_8);
                final byte[] pw = pass.getBytes(StandardCharsets.UTF_8);
                final ByteArrayOutputStream b = new ByteArrayOutputStream();
                b.write(1);
                b.write(u.length);
                b.write(u, 0, u.length);
                b.write(pw.length);
                b.write(pw, 0, pw.length);
                out.write(b.toByteArray());
                out.flush();
                read(in);
                if (read(in) != 0) {
                    throw new IOException("SOCKS5: login refused");
                }
            }
            reached = true;
            health.up();
            final byte[] name = h.getBytes(StandardCharsets.UTF_8);
            final ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(new byte[] {5, 1, 0, 3, (byte) name.length}, 0, 5);
            b.write(name, 0, name.length);
            b.write(p >> 8);
            b.write(p & 0xff);
            out.write(b.toByteArray());
            out.flush();
            if (read(in) != 5) {
                throw new IOException("SOCKS5: bad answer");
            }
            final int rep = read(in);
            read(in);
            final int atyp = read(in);
            final int skip = atyp == 1 ? 4 : atyp == 4 ? 16 : atyp == 3 ? read(in) : -1;
            if (skip < 0) {
                throw new IOException("SOCKS5: bad answer");
            }
            for (int i = 0; i < skip + 2; i++) {
                read(in);
            }
            if (rep != 0) {
                throw new IOException("SOCKS5: refused (" + rep + ")");
            }
            if (in.available() > 0) {
                throw new IOException("SOCKS5: unexpected data");
            }
            return s;
        } catch (final IOException | RuntimeException e) {
            closeQuietly(s);
            if (!reached) {
                health.down(String.valueOf(e.getMessage()));
            }
            throw e;
        }
    }

    private static int read(final InputStream in) throws IOException {
        final int b = in.read();
        if (b < 0) {
            throw new IOException("Proxy closed the connection");
        }
        return b;
    }

    private static String line(final InputStream in) throws IOException {
        final StringBuilder sb = new StringBuilder();
        while (true) {
            final int c = in.read();
            if (c < 0) {
                return sb.length() == 0 ? null : sb.toString();
            }
            if (c == '\n') {
                final int n = sb.length();
                return n > 0 && sb.charAt(n - 1) == '\r' ? sb.substring(0, n - 1) : sb.toString();
            }
            sb.append((char) c);
        }
    }
}
