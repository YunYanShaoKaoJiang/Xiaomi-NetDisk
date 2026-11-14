package io.github.eta.fmnet;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Tiny reflection helper (module code must not depend on compile-time target classes). */
public final class Reflect {
    private Reflect() {
    }

    public static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Class<?> cur = c;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(c.getName() + "#" + name);
    }

    public static Object get(Object o, String name) {
        if (o == null) {
            return null;
        }
        try {
            return field(o.getClass(), name).get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean getBool(Object o, String name, boolean def) {
        Object v = get(o, name);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    public static int getInt(Object o, String name, int def) {
        Object v = get(o, name);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    public static String getString(Object o, String name) {
        Object v = get(o, name);
        return v == null ? null : String.valueOf(v);
    }

    public static void set(Object o, String name, Object value) {
        if (o == null) {
            return;
        }
        try {
            field(o.getClass(), name).set(o, value);
        } catch (Throwable t) {
            L.e("set field " + name + " failed", t);
        }
    }

    public static Object call(Object o, String name) {
        if (o == null) {
            return null;
        }
        try {
            Method m = o.getClass().getMethod(name);
            m.setAccessible(true);
            return m.invoke(o);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Object call(Object o, String name, Class<?>[] types, Object[] args) {
        if (o == null) {
            return null;
        }
        try {
            java.lang.reflect.Method m = o.getClass().getMethod(name, types);
            m.setAccessible(true);
            return m.invoke(o, args);
        } catch (Throwable t) {
            return null;
        }
    }

    public static Object callStatic(Class<?> c, String name, Class<?>[] types, Object[] args) throws Exception {
        Method m = c.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }
}
