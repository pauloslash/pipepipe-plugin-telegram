package io.github.pauloslash.telegram;

import dalvik.system.DexClassLoader;

/**
 * Loads the plugin's own classes and bundled libraries before asking the host: the host app has
 * its own (R8-shrunk) Kotlin and other libraries, which must not be mixed with the plugin's. Only
 * the platform and the PipePipe plugin API come from the parent.
 */
final class ChildFirstLoader extends DexClassLoader {

    private static final String[] PARENT_FIRST = {
            "java.", "javax.", "android.", "dalvik.", "j$.", "org.json.", "org.xml.",
            "org.w3c.", "sun.", "libcore.", "org.apache.harmony.",
            "org.schabi.newpipe.extractor.", "com.grack.nanojson.",
            "io.github.pauloslash.telegram.TelegramPlugin",
    };

    ChildFirstLoader(final String dexPath, final ClassLoader parent) {
        super(dexPath, null, null, parent);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve)
            throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> c = findLoadedClass(name);
            if (c != null) {
                return c;
            }
            for (final String prefix : PARENT_FIRST) {
                if (name.startsWith(prefix)) {
                    return super.loadClass(name, resolve);
                }
            }
            try {
                c = findClass(name);
            } catch (final ClassNotFoundException e) {
                return super.loadClass(name, resolve);
            }
            return c;
        }
    }
}
