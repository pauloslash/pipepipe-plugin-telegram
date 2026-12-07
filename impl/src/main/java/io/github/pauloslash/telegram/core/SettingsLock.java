package io.github.pauloslash.telegram.core;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.schabi.newpipe.extractor.plugin.PluginPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * A password for the plugin's settings (Android only; the same file in every plugin of this
 * author). None by default. The on/off setting [key] opens a dialog to set, change or remove it;
 * its hash is kept in "{key}_hash" (a setting the screen does not show). While a password is set,
 * the plugin's settings screen asks for it each time it opens: cancelled or wrong, the screen
 * closes. The screen is found by the switch [key] on it (androidx.preference, by name), so [key]
 * must be unique to the plugin.
 */
final class SettingsLock {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int ROUNDS = 20000;
    private static PluginPreferences prefs;
    private static String key;
    /** set, current, new, repeat, wrong, mismatch, saved, removed, ask, retry, cancel */
    private static String[] texts;
    private static Application app;
    private static boolean unlocked;
    private static boolean asking;
    private static boolean editing;
    private static final Map<Activity, Boolean> WATCHED = Collections.synchronizedMap(new WeakHashMap<>());

    private SettingsLock() {
    }

    /**
     * [t]: the texts, in order: the title of the dialog to set it, "current password", "new
     * password (empty = none)", "repeat the new password", "wrong password", "the passwords differ",
     * "password saved", "password removed", "password of the settings", "open the settings again".
     */
    static synchronized void install(final PluginPreferences p, final String switchKey, final String[] t) {
        if (prefs != null || p == null) {
            return;
        }
        prefs = p;
        key = switchKey;
        texts = t;
        p.addChangeListener(changed -> {
            if (key.equals(changed) && prefs.getBoolean(key)) {
                MAIN.post(SettingsLock::edit);
            }
        });
        try {
            app = (Application) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
        } catch (final Exception e) {
            return;
        }
        if (app == null) {
            return;
        }
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(final Activity activity) {
                front = new java.lang.ref.WeakReference<>(activity);
                watch(activity);
                check(activity);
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
    }

    private static java.lang.ref.WeakReference<Activity> front;

    private static boolean hasPassword() {
        final String h = prefs.getString(key + "_hash");
        return h != null && !h.isEmpty();
    }

    /** A settings screen: each layout checks whether the plugin's screen is on it. */
    private static void watch(final Activity activity) {
        if (!activity.getClass().getName().toLowerCase().contains("setting") || WATCHED.containsKey(activity)) {
            return;
        }
        WATCHED.put(activity, Boolean.TRUE);
        try {
            activity.getWindow().getDecorView().getViewTreeObserver().addOnGlobalLayoutListener(() -> check(activity));
        } catch (final RuntimeException ignored) {
            // no window
        }
    }

    /** The plugin's screen shown and locked: the password asked; the screen gone: locked again. */
    private static void check(final Activity activity) {
        if (prefs == null || asking || editing) {
            return;
        }
        final boolean shown = screenShown(activity);
        if (!shown) {
            unlocked = false;
            return;
        }
        if (unlocked || !hasPassword()) {
            return;
        }
        asking = true;
        MAIN.post(() -> ask(activity));
    }

    private static void ask(final Activity activity) {
        if (activity.isFinishing()) {
            asking = false;
            return;
        }
        final EditText field = password(activity);
        try {
            final AlertDialog d = new AlertDialog.Builder(activity)
                    .setTitle(texts[8])
                    .setView(box(activity, field))
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNegativeButton(android.R.string.cancel, (x, w) -> leave(activity))
                    .create();
            d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (matches(field.getText().toString())) {
                    unlocked = true;
                    asking = false;
                    d.dismiss();
                } else {
                    Toast.makeText(activity, texts[4], Toast.LENGTH_SHORT).show();
                    d.dismiss();
                    leave(activity);
                }
            }));
            d.show();
        } catch (final RuntimeException e) {
            leave(activity);
        }
    }

    /** Out of the plugin's screen (back), then ready to ask again. */
    private static void leave(final Activity activity) {
        try {
            activity.onBackPressed();
        } catch (final RuntimeException e) {
            activity.finish();
        }
        MAIN.postDelayed(() -> asking = false, 400);
    }

    /** The dialog to set, change or remove the password (the switch [key] turned on). */
    private static void edit() {
        final Activity activity = front == null ? null : front.get();
        if (activity == null || activity.isFinishing() || editing) {
            if (activity == null && app != null) {
                Toast.makeText(app, texts[9], Toast.LENGTH_LONG).show();
            }
            prefs.putBoolean(key, false);
            return;
        }
        editing = true;
        final boolean had = hasPassword();
        final EditText current = password(activity);
        final EditText fresh = password(activity);
        final EditText again = password(activity);
        final LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        final int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        if (had) {
            box.addView(label(activity, texts[1]));
            box.addView(current);
        }
        box.addView(label(activity, texts[2]));
        box.addView(fresh);
        box.addView(label(activity, texts[3]));
        box.addView(again);
        try {
            final AlertDialog d = new AlertDialog.Builder(activity)
                    .setTitle(texts[0])
                    .setView(box)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener(x -> {
                        editing = false;
                        prefs.putBoolean(key, false);
                        off(activity);
                    })
                    .create();
            d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (had && !matches(current.getText().toString())) {
                    Toast.makeText(activity, texts[4], Toast.LENGTH_SHORT).show();
                    return;
                }
                final String a = fresh.getText().toString();
                if (!a.equals(again.getText().toString())) {
                    Toast.makeText(activity, texts[5], Toast.LENGTH_SHORT).show();
                    return;
                }
                if (a.isEmpty()) {
                    prefs.putString(key + "_hash", "");
                    if (had) {
                        Toast.makeText(activity, texts[7], Toast.LENGTH_SHORT).show();
                    }
                } else {
                    prefs.putString(key + "_hash", hash(a, null));
                    Toast.makeText(activity, texts[6], Toast.LENGTH_SHORT).show();
                }
                // set from this screen: it stays open until left
                unlocked = true;
                d.dismiss();
            }));
            d.show();
        } catch (final RuntimeException e) {
            editing = false;
            prefs.putBoolean(key, false);
        }
    }

    private static EditText password(final Activity activity) {
        final EditText e = new EditText(activity);
        // single line first: it would undo the hidden text
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setTransformationMethod(PasswordTransformationMethod.getInstance());
        return e;
    }

    private static View box(final Activity activity, final View inner) {
        final LinearLayout box = new LinearLayout(activity);
        final int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(inner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private static TextView label(final Activity activity, final String text) {
        final TextView t = new TextView(activity);
        t.setText(text);
        return t;
    }

    // ---------------------------------------------------------------- the hash

    private static boolean matches(final String password) {
        final String stored = prefs.getString(key + "_hash");
        if (stored == null || stored.isEmpty()) {
            return true;
        }
        final int i = stored.indexOf(':');
        return i > 0 && MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8),
                hash(password, stored.substring(0, i)).getBytes(StandardCharsets.UTF_8));
    }

    /** "salt:hash" (hex), SHA-256 repeated; a new salt when [salt] is null. */
    private static String hash(final String password, final String salt) {
        try {
            String s = salt;
            if (s == null) {
                final byte[] b = new byte[16];
                new SecureRandom().nextBytes(b);
                s = hex(b);
            }
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = (s + password).getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < ROUNDS; i++) {
                h = md.digest(h);
            }
            return s + ":" + hex(h);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(final byte[] b) {
        final StringBuilder sb = new StringBuilder();
        for (final byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- the screen (by name)

    /** The switch [key] on the screen in front: the plugin's settings are open. */
    private static boolean screenShown(final Activity activity) {
        return pref(activity) != null;
    }

    /** The switch shown off again (the screen does not hear changes made here). */
    private static void off(final Activity activity) {
        final Object p = pref(activity);
        if (p != null) {
            try {
                p.getClass().getMethod("setChecked", boolean.class).invoke(p, false);
            } catch (final Exception ignored) {
                // not a switch
            }
        }
    }

    private static Object pref(final Activity activity) {
        final List<Object> fragments = new ArrayList<>();
        try {
            final Object manager = activity.getClass().getMethod("getSupportFragmentManager").invoke(activity);
            try {
                collect(manager, fragments, 0);
            } catch (final NoSuchMethodException e) {
                // a release app may lack getFragments(): the screen in its settings holder
                final String[] packages = {activity.getPackageName(), "org.schabi.newpipe"};
                for (final String pkg : packages) {
                    final int id = activity.getResources().getIdentifier("settings_fragment_holder", "id", pkg);
                    if (id != 0) {
                        final Object f = manager.getClass().getMethod("findFragmentById", int.class).invoke(manager, id);
                        if (f != null) {
                            fragments.add(f);
                        }
                        break;
                    }
                }
            }
        } catch (final Exception e) {
            return null;
        }
        for (final Object f : fragments) {
            try {
                final Object p = f.getClass().getMethod("findPreference", CharSequence.class).invoke(f, key);
                if (p != null && visible(f)) {
                    return p;
                }
            } catch (final Exception ignored) {
                // not a settings screen
            }
        }
        return null;
    }

    /** A screen in view (a page left behind stays attached); unknown (no such method): yes. */
    private static boolean visible(final Object fragment) {
        try {
            final Object v = fragment.getClass().getMethod("isVisible").invoke(fragment);
            return !(v instanceof Boolean) || (Boolean) v;
        } catch (final Exception e) {
            return true;
        }
    }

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
}
