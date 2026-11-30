package io.github.pauloslash.telegram;

import android.app.Application;
import android.os.Build;

import org.schabi.newpipe.extractor.StreamingService;
import org.schabi.newpipe.extractor.plugin.PipePipePlugin;
import org.schabi.newpipe.extractor.plugin.PluginContext;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;

import javax.annotation.Nonnull;

/**
 * Entry point. Only this small class is loaded by the host's class loader: the real plugin
 * (Kotlin code and bundled libraries, under {@code tg-impl/} in the package) is extracted to the
 * app's code cache and loaded by a {@link ChildFirstLoader}, so that its libraries never mix with
 * the host's copies.
 */
public final class TelegramPlugin implements PipePipePlugin {

    private static final String IMPL_CLASS = "io.github.pauloslash.telegram.Impl";
    private static final String[] ZIPS = {"tg-impl/code.zip", "tg-impl/libs.zip"};

    @Nonnull
    @Override
    public StreamingService createService(final int serviceId,
                                          @Nonnull final PluginContext context) {
        if (Build.VERSION.SDK_INT < 26) {
            throw new IllegalStateException("O plugin Telegram precisa do Android 8.0 ou mais novo");
        }
        try {
            final Application app = application();
            final ClassLoader loader = implLoader(app);
            final Class<?> impl = Class.forName(IMPL_CLASS, true, loader);
            final Method create = impl.getMethod("create", int.class, PluginContext.class,
                    Application.class);
            return (StreamingService) create.invoke(null, serviceId, context, app);
        } catch (final RuntimeException e) {
            throw e;
        } catch (final Exception e) {
            throw new IllegalStateException("Não foi possível carregar o plugin Telegram", e);
        }
    }

    static Application application() throws Exception {
        final Class<?> at = Class.forName("android.app.ActivityThread");
        return (Application) at.getMethod("currentApplication").invoke(null);
    }

    private ClassLoader implLoader(final Application app) throws IOException {
        // A new folder per package content, so an updated plugin never reads stale code
        final String version = stamp();
        final File dir = new File(app.getCodeCacheDir(), "plugin-telegram/" + version);
        final StringBuilder path = new StringBuilder();
        for (final String name : ZIPS) {
            final File out = new File(dir, name.substring(name.lastIndexOf('/') + 1));
            if (!out.isFile()) {
                extract(name, out);
            }
            if (path.length() > 0) {
                path.append(File.pathSeparatorChar);
            }
            path.append(out.getAbsolutePath());
        }
        // code of older versions of the plugin
        final File[] old = dir.getParentFile().listFiles();
        if (old != null) {
            for (final File f : old) {
                if (!f.getName().equals(version)) {
                    deleteTree(f);
                }
            }
        }
        return new ChildFirstLoader(path.toString(), TelegramPlugin.class.getClassLoader());
    }

    private static void deleteTree(final File f) {
        final File[] children = f.listFiles();
        if (children != null) {
            for (final File c : children) {
                deleteTree(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** The installed package file (size and date): changes with every plugin update. */
    private String stamp() throws IOException {
        final java.net.URL url = TelegramPlugin.class.getClassLoader().getResource(ZIPS[0]);
        if (url == null) {
            throw new IOException("Missing " + ZIPS[0] + " in the plugin package");
        }
        String path = url.toString();
        final int bang = path.indexOf("!/");
        if (bang > 0) {
            path = path.substring(0, bang);
        }
        path = path.replaceFirst("^jar:", "").replaceFirst("^file:", "");
        final File pkg = new File(java.net.URLDecoder.decode(path, "UTF-8"));
        return Long.toHexString(pkg.length()) + "-" + Long.toHexString(pkg.lastModified());
    }

    private InputStream resource(final String name) throws IOException {
        final InputStream in = TelegramPlugin.class.getClassLoader().getResourceAsStream(name);
        if (in == null) {
            throw new IOException("Missing " + name + " in the plugin package");
        }
        return in;
    }

    private void extract(final String name, final File out) throws IOException {
        final File parent = out.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create " + parent);
        }
        final File tmp = new File(out.getPath() + ".tmp");
        try (InputStream in = resource(name); OutputStream o = new FileOutputStream(tmp)) {
            final byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                o.write(buf, 0, n);
            }
        }
        // Android 14+: code loaded at runtime must not be writable
        //noinspection ResultOfMethodCallIgnored
        tmp.setReadOnly();
        if (!tmp.renameTo(out)) {
            throw new IOException("Cannot write " + out);
        }
    }
}
