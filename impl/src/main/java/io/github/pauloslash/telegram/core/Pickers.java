package io.github.pauloslash.telegram.core;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;

import org.schabi.newpipe.extractor.plugin.PluginPreferences;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Settings chosen from a list (Android only). PipePipe's plugin settings are only texts and
 * switches, so each one is a switch ("{key}_pick"): turned on, it opens the list of its choices
 * over the settings screen and keeps the one picked in {key} (a text setting the plugin reads).
 * The settings screen does not hear changes made from here, so its switch is turned off and its
 * summary shows the choice through the screen itself (androidx.preference, by name).
 */
final class Pickers {
    private static final String SUFFIX = "_pick";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<Activity> front;
    private static Application app;
    private static boolean watching;
    /** The preferences heard and their lists (a service may be created more than once). */
    private static final List<PluginPreferences> PREFS = new ArrayList<>();
    private static final List<JsonArray> LISTS = new ArrayList<>();
    private static final Set<String> OPEN = new HashSet<>();
    /** The switches that do something once (asked first) and turn themselves off: their preferences and keys. */
    private static final List<PluginPreferences> ACTION_PREFS = new ArrayList<>();
    private static final List<String> ACTION_KEYS = new ArrayList<>();
    /** The settings screens already watched (their layout updates the summaries). */
    private static final Map<Activity, Boolean> WATCHED = Collections.synchronizedMap(new WeakHashMap<>());

    /** A setting's text worked out each time the screen shows it (the VPN's state). */
    interface Summary {
        String text();
    }

    private static final Map<String, Summary> SUMMARIES = Collections.synchronizedMap(new java.util.LinkedHashMap<>());
    /**
     * A setting only this plugin has (its password switch): the screen shown is this plugin's only
     * when it is on it. Every ExtSmith plugin has the same keys for its lists and its VPN, and each
     * one hears every settings screen of the app.
     */
    static volatile String marker;

    private Pickers() {
    }

    /** The text of [key] from [s], on this plugin's settings screen. */
    static synchronized void summary(final String key, final Summary s) {
        SUMMARIES.put(key, s);
        watch();
    }

    /** The texts on the screen in front updated now (a result arrived). */
    static void refreshNow() {
        MAIN.post(() -> {
            final Activity a = front == null ? null : front.get();
            if (a != null && !a.isFinishing()) {
                refresh(a);
            }
        });
    }

    /** Hears the switches of [pickers] (key, title, labels, values, hint each); [retry]: no screen to show it on. */
    static synchronized void install(final PluginPreferences prefs, final JsonArray pickers, final String retry) {
        if (pickers == null || pickers.isEmpty() || PREFS.contains(prefs)) {
            return;
        }
        PREFS.add(prefs);
        LISTS.add(pickers);
        watch();
        prefs.addChangeListener(changed -> {
            if (changed == null || !changed.endsWith(SUFFIX) || !prefs.getBoolean(changed)) {
                return;
            }
            final String key = changed.substring(0, changed.length() - SUFFIX.length());
            for (int i = 0; i < pickers.size(); i++) {
                final JsonObject p = pickers.getObject(i);
                if (key.equals(p.getString("key", ""))) {
                    MAIN.post(() -> show(prefs, changed, p, retry));
                    return;
                }
            }
        });
    }

    /**
     * A switch that does [run] once: turned on, it asks [question] (OK / cancel), shows [done] when
     * done and turns itself off; [retry]: no screen to ask on.
     */
    static synchronized void action(final PluginPreferences prefs, final String switchKey, final String question,
                                    final String done, final String retry, final Runnable run) {
        for (int i = 0; i < ACTION_KEYS.size(); i++) {
            if (ACTION_PREFS.get(i) == prefs && ACTION_KEYS.get(i).equals(switchKey)) {
                return;
            }
        }
        ACTION_PREFS.add(prefs);
        ACTION_KEYS.add(switchKey);
        watch();
        prefs.addChangeListener(changed -> {
            if (switchKey.equals(changed) && prefs.getBoolean(changed)) {
                MAIN.post(() -> ask(prefs, switchKey, question, done, retry, run));
            }
        });
    }

    /**
     * Opens Android's VPN settings (the VPN apps, always-on VPN), for the plugin's "Android VPN";
     * where a system has no such screen, its network settings, or its settings.
     */
    static void openVpnSettings() {
        final Activity a = front == null ? null : front.get();
        final Context c = a != null ? a : app;
        if (c == null) {
            return;
        }
        for (final String action : new String[]{"android.settings.VPN_SETTINGS", "android.settings.WIRELESS_SETTINGS", "android.settings.SETTINGS"}) {
            try {
                final Intent i = new Intent(action);
                if (a == null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                c.startActivity(i);
                return;
            } catch (final Throwable ignored) {
                // the next one
            }
        }
    }

    private static void ask(final PluginPreferences prefs, final String switchKey, final String question,
                            final String done, final String retry, final Runnable run) {
        final Activity activity = front == null ? null : front.get();
        if (question == null) {
            // Nothing to confirm (a test): done at once, the switch off again
            off(prefs, switchKey, activity);
            run.run();
            return;
        }
        if (activity == null || activity.isFinishing() || !OPEN.add(switchKey)) {
            if (activity == null && app != null) {
                Toast.makeText(app, retry, Toast.LENGTH_LONG).show();
            }
            off(prefs, switchKey, activity);
            return;
        }
        try {
            new AlertDialog.Builder(activity)
                    .setMessage(question)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        try {
                            run.run();
                            Toast.makeText(activity, done, Toast.LENGTH_SHORT).show();
                        } catch (final RuntimeException e) {
                            Toast.makeText(activity, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener(d -> {
                        OPEN.remove(switchKey);
                        off(prefs, switchKey, activity);
                    })
                    .show();
        } catch (final RuntimeException e) {
            OPEN.remove(switchKey);
            off(prefs, switchKey, activity);
        }
    }

    /**
     * Expires the WebView cookies of [urls] (the web login of the app): CookieManager removes nothing
     * by site, so each cookie it sends there is set again already expired.
     */
    static void clearWebCookies(final List<String> urls) {
        final android.webkit.CookieManager manager = android.webkit.CookieManager.getInstance();
        for (final String url : urls) {
            final String header = manager.getCookie(url);
            final String host = android.net.Uri.parse(url).getHost();
            if (header == null || host == null) {
                continue;
            }
            final String[] parts = host.split("\\.");
            final String parent = parts.length >= 2 ? parts[parts.length - 2] + "." + parts[parts.length - 1] : host;
            for (final String pair : header.split(";")) {
                final String name = pair.split("=", 2)[0].trim();
                if (name.isEmpty()) {
                    continue;
                }
                for (final String domain : new String[] {null, host, "." + parent}) {
                    manager.setCookie(url, name + "=; Max-Age=0; Path=/" + (url.startsWith("https") ? "; Secure" : "")
                            + (domain == null ? "" : "; Domain=" + domain));
                }
            }
        }
        manager.flush();
    }

    /**
     * The app's cache of lists and pages (kept in memory a while): the entries of [serviceId] only
     * (its keys are the service number, the URL and the kind), by name; nothing when not found.
     */
    static void clearAppCache(final int serviceId) {
        if (serviceId < 0) {
            return;
        }
        try {
            final ClassLoader loader = app != null ? app.getClassLoader() : Pickers.class.getClassLoader();
            final Class<?> c = Class.forName("org.schabi.newpipe.util.InfoCache", true, loader);
            final java.lang.reflect.Field f = c.getDeclaredField("LRU_CACHE");
            f.setAccessible(true);
            final Object lru = f.get(null);
            synchronized (lru) {
                final Map<?, ?> all = (Map<?, ?>) lru.getClass().getMethod("snapshot").invoke(lru);
                final java.lang.reflect.Method remove = lru.getClass().getMethod("remove", Object.class);
                final String id = String.valueOf(serviceId);
                for (final Object k : all.keySet()) {
                    final String key = String.valueOf(k);
                    int i = 0;
                    while (i < key.length() && Character.isDigit(key.charAt(i))) {
                        i++;
                    }
                    if (key.substring(0, i).equals(id)) {
                        remove.invoke(lru, k);
                    }
                }
            }
        } catch (final Throwable ignored) {
            // another app version: the cache empties itself after a while
        }
    }

    private static void show(final PluginPreferences prefs, final String switchKey, final JsonObject p,
                             final String retry) {
        final String key = p.getString("key", "");
        final Activity activity = front == null ? null : front.get();
        if (activity == null || activity.isFinishing() || !OPEN.add(key)) {
            if (activity == null && app != null) {
                Toast.makeText(app, retry, Toast.LENGTH_LONG).show();
            }
            off(prefs, switchKey, activity);
            return;
        }
        final JsonArray labels = p.getArray("labels");
        final JsonArray values = p.getArray("values");
        final String[] items = new String[Math.min(labels.size(), values.size())];
        for (int i = 0; i < items.length; i++) {
            items[i] = labels.getString(i, "");
        }
        try {
            new AlertDialog.Builder(activity)
                    .setTitle(p.getString("title", key))
                    .setSingleChoiceItems(items, chosen(prefs, p), (d, which) -> {
                        prefs.putString(key, values.getString(which, ""));
                        d.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener(d -> {
                        OPEN.remove(key);
                        off(prefs, switchKey, activity);
                    })
                    .show();
        } catch (final RuntimeException e) {
            OPEN.remove(key);
            off(prefs, switchKey, activity);
        }
    }

    /** The switch off again, in the settings and on the screen, and the summaries updated. */
    private static void off(final PluginPreferences prefs, final String switchKey, final Activity activity) {
        prefs.putBoolean(switchKey, false);
        if (activity != null) {
            refresh(activity);
        }
    }

    /** The position of the value set in the list of [p] (0 = the first one, the default). */
    private static int chosen(final PluginPreferences prefs, final JsonObject p) {
        final String v = prefs.getString(p.getString("key", ""));
        final String current = v == null ? "" : v.trim();
        final JsonArray labels = p.getArray("labels");
        final JsonArray values = p.getArray("values");
        for (int i = 0; i < Math.min(labels.size(), values.size()); i++) {
            if (values.getString(i, "").equalsIgnoreCase(current) || labels.getString(i, "").equalsIgnoreCase(current)) {
                return i;
            }
        }
        return 0;
    }

    /**
     * On the settings screen in front: each switch of a list off (when its setting is) and its
     * summary "choice · hint". Done by name: nothing happens when the screen is not found.
     */
    private static void refresh(final Activity activity) {
        final List<Object> fragments = new ArrayList<>();
        try {
            final Object manager = activity.getClass().getMethod("getSupportFragmentManager").invoke(activity);
            try {
                collect(manager, fragments, 0);
            } catch (final NoSuchMethodException e) {
                // a release app may lack getFragments(): the screen in its settings holder
                final Object f = holder(activity, manager);
                if (f != null) {
                    fragments.add(f);
                }
            }
        } catch (final Exception e) {
            return;
        }
        if (fragments.isEmpty()) {
            return;
        }
        final String own = marker;
        if (own != null && !own.isEmpty() && find(fragments, own) == null) {
            // Another plugin's screen (the same keys): left to it
            return;
        }
        final List<Map.Entry<String, Summary>> summaries;
        synchronized (SUMMARIES) {
            summaries = new ArrayList<>(SUMMARIES.entrySet());
        }
        for (final Map.Entry<String, Summary> e : summaries) {
            final Object pref = find(fragments, e.getKey());
            if (pref == null) {
                continue;
            }
            try {
                final String text = e.getValue().text();
                final Object old = pref.getClass().getMethod("getSummary").invoke(pref);
                if (old == null || !text.contentEquals(old.toString())) {
                    pref.getClass().getMethod("setSummary", CharSequence.class).invoke(pref, text);
                }
            } catch (final Exception ignored) {
                // a method the app does not have
            }
        }
        final List<PluginPreferences> prefsList;
        final List<JsonArray> lists;
        synchronized (Pickers.class) {
            prefsList = new ArrayList<>(PREFS);
            lists = new ArrayList<>(LISTS);
        }
        final List<PluginPreferences> actionPrefs;
        final List<String> actionKeys;
        synchronized (Pickers.class) {
            actionPrefs = new ArrayList<>(ACTION_PREFS);
            actionKeys = new ArrayList<>(ACTION_KEYS);
        }
        for (int n = 0; n < actionKeys.size(); n++) {
            final Object pref = find(fragments, actionKeys.get(n));
            if (pref != null && !actionPrefs.get(n).getBoolean(actionKeys.get(n))) {
                try {
                    pref.getClass().getMethod("setChecked", boolean.class).invoke(pref, false);
                } catch (final Exception ignored) {
                    // not a switch
                }
            }
        }
        for (int n = 0; n < prefsList.size(); n++) {
            final PluginPreferences prefs = prefsList.get(n);
            final JsonArray pickers = lists.get(n);
            for (int i = 0; i < pickers.size(); i++) {
                final JsonObject p = pickers.getObject(i);
                final String switchKey = p.getString("key", "") + SUFFIX;
                final Object pref = find(fragments, switchKey);
                if (pref == null) {
                    continue;
                }
                try {
                    final String label = p.getArray("labels").getString(chosen(prefs, p), "");
                    final String hint = p.getString("hint", "");
                    final String summary = hint.isEmpty() ? label : label + " · " + hint;
                    final Object old = pref.getClass().getMethod("getSummary").invoke(pref);
                    if (old == null || !summary.contentEquals(old.toString())) {
                        pref.getClass().getMethod("setSummary", CharSequence.class).invoke(pref, summary);
                    }
                    // off when the setting is (setChecked does nothing when it already is)
                    if (!prefs.getBoolean(switchKey)) {
                        pref.getClass().getMethod("setChecked", boolean.class).invoke(pref, false);
                    }
                } catch (final Exception ignored) {
                    // another screen with the same key, or a method the app does not have
                }
            }
        }
    }

    /** The fragment in the settings holder of PipePipe's settings screen (by its view id's name). */
    private static Object holder(final Activity activity, final Object manager) throws Exception {
        final String[] packages = {activity.getPackageName(), "org.schabi.newpipe"};
        for (final String pkg : packages) {
            final int id = activity.getResources().getIdentifier("settings_fragment_holder", "id", pkg);
            if (id != 0) {
                return manager.getClass().getMethod("findFragmentById", int.class).invoke(manager, id);
            }
        }
        return null;
    }

    /** The fragments of a FragmentManager and of their children. */
    private static void collect(final Object manager, final List<Object> out, final int depth) throws Exception {
        if (manager == null || depth > 2) {
            return;
        }
        final Object list = manager.getClass().getMethod("getFragments").invoke(manager);
        if (!(list instanceof List)) {
            return;
        }
        for (final Object f : (List<?>) list) {
            if (f == null) {
                continue;
            }
            out.add(f);
            try {
                collect(f.getClass().getMethod("getChildFragmentManager").invoke(f), out, depth + 1);
            } catch (final Exception ignored) {
                // a fragment not attached
            }
        }
    }

    private static Object find(final List<Object> fragments, final String key) {
        for (final Object f : fragments) {
            try {
                final Object pref = f.getClass().getMethod("findPreference", CharSequence.class).invoke(f, key);
                if (pref != null) {
                    return pref;
                }
            } catch (final Exception ignored) {
                // not a settings screen
            }
        }
        return null;
    }

    /** A settings screen: its layouts update the summaries (also when the plugin's page opens in it). */
    private static void watchScreen(final Activity activity) {
        if (!activity.getClass().getName().toLowerCase().contains("setting") || WATCHED.containsKey(activity)) {
            return;
        }
        WATCHED.put(activity, Boolean.TRUE);
        final View decor = activity.getWindow().getDecorView();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(() -> refresh(activity));
    }

    /** Keeps the activity in front, to show the list over it. */
    private static void watch() {
        if (watching) {
            return;
        }
        try {
            app = (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app == null) {
                return;
            }
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityResumed(final Activity activity) {
                    front = new WeakReference<>(activity);
                    try {
                        watchScreen(activity);
                    } catch (final RuntimeException ignored) {
                        // no window yet
                    }
                }

                @Override
                public void onActivityPaused(final Activity activity) {
                }

                @Override
                public void onActivityCreated(final Activity activity, final Bundle state) {
                }

                @Override
                public void onActivityStarted(final Activity activity) {
                }

                @Override
                public void onActivityStopped(final Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(final Activity activity, final Bundle state) {
                }

                @Override
                public void onActivityDestroyed(final Activity activity) {
                    if (front != null && front.get() == activity) {
                        front = null;
                    }
                }
            });
            watching = true;
        } catch (final Exception ignored) {
            // no application: no lists (the values can still be set by hand)
        }
    }
}
