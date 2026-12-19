package dev.toolkit.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Generic method invocation: the invalidation half of an edit.
 *
 * <p>Some values are not consumed directly. A villager's reputation is consumed
 * by a price calculation that runs at trade time and materialises the result
 * into each {@code MerchantOffer}'s {@code specialPriceDiff}; writing the
 * reputation alone changes nothing that is already priced. The entry point that
 * re-derives it is a method, so the editor needs a way to call a method it did
 * not compile against.
 *
 * <p>This class deliberately has no knowledge of any game type: it finds methods
 * by exact name on the live object's class hierarchy, orders them from fewest
 * parameters upwards, and fills each parameter with the first live context
 * object that is assignable to it. A zero-argument method always matches. The
 * resolved signature and the returned value are reported, so a hook in a patch
 * file is never silently a no-op: an unknown name, an unsatisfiable parameter or
 * a throwing method fails the patch.
 */
public final class Invocation {

    public record Result(boolean ok, String message, String signature) {
        public static Result ok(String message, String signature) {
            return new Result(true, message, signature);
        }

        public static Result fail(String message) {
            return new Result(false, message, "");
        }
    }

    private Invocation() {}

    public static Result invokeByName(Object target, String methodName, List<Object> context) {
        if (target == null) {
            return Result.fail("no target object");
        }
        if (methodName == null || methodName.isBlank()) {
            return Result.fail("empty method name");
        }
        List<Method> candidates = new ArrayList<>();
        for (Class<?> cursor = target.getClass(); cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Method method : cursor.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()) {
                    continue;
                }
                if (!method.getName().equals(methodName)) {
                    continue;
                }
                if (Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                candidates.add(method);
            }
        }
        if (candidates.isEmpty()) {
            return Result.fail("no instance method named '" + methodName + "' on "
                    + target.getClass().getName());
        }
        candidates.sort(Comparator.comparingInt(Method::getParameterCount));

        List<String> rejected = new ArrayList<>();
        for (Method method : candidates) {
            Object[] arguments = bind(method, context);
            if (arguments == null) {
                rejected.add(signature(method) + " (no live argument matches)");
                continue;
            }
            try {
                method.setAccessible(true);
                Object returned = method.invoke(target, arguments);
                String signature = signature(method);
                String resultText = method.getReturnType() == void.class
                        ? ""
                        : " result=" + Values.render(returned, 80);
                return Result.ok(signature + resultText, signature);
            } catch (InvocationTargetException wrapped) {
                Throwable cause = wrapped.getCause() == null ? wrapped : wrapped.getCause();
                return Result.fail(signature(method) + " threw " + cause);
            } catch (Throwable failure) {
                return Result.fail(signature(method) + " could not be invoked: " + failure);
            }
        }
        return Result.fail("no overload of '" + methodName + "' could be bound"
                + (rejected.isEmpty() ? "" : ": " + String.join("; ", rejected)));
    }

    /** Fills every parameter position with the first assignable context object. */
    private static Object[] bind(Method method, List<Object> context) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        Object[] arguments = new Object[parameterTypes.length];
        List<Object> pool = context == null ? List.of() : context;
        for (int i = 0; i < parameterTypes.length; i++) {
            Class<?> wanted = parameterTypes[i];
            Object match = null;
            for (Object candidate : pool) {
                if (candidate == null) {
                    continue;
                }
                if (wanted.isInstance(candidate)) {
                    match = candidate;
                    break;
                }
            }
            if (match == null) {
                return null;
            }
            arguments[i] = match;
        }
        return arguments;
    }

    private static String signature(Method method) {
        StringBuilder out = new StringBuilder(method.getName()).append('(');
        Class<?>[] parameterTypes = method.getParameterTypes();
        for (int i = 0; i < parameterTypes.length; i++) {
            if (i > 0) {
                out.append(", ");
            }
            out.append(Values.simpleType(parameterTypes[i]));
        }
        out.append(") on ").append(method.getDeclaringClass().getName());
        return out.toString();
    }
}
