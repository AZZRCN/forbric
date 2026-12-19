package net.fabricmc.fabric.impl.base.event;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The stand-in invoker handed out by an event that this port refuses to dispatch.
 *
 * <h2>The defect this exists for (measured 2026-10-24)</h2>
 * A refusing event used to leave {@code Event.invoker()} <b>null</b>, because nothing ever called
 * {@code EventFactory}. That is invisible until a mod reads the invoker itself instead of registering a
 * listener. c2me does exactly that - it takes {@code ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE} to see
 * whether the event is array-backed, then calls {@code invoker()} to dispatch. Measured cost of the null:
 *
 * <pre>
 *   server log: 300 x NullPointerException "... \"Event.invoker()\" is null"
 *   client log: 5128 x the same
 * </pre>
 *
 * and <b>not one of the five gates counted them</b>, because an NPE thrown inside a mod's dispatch path is
 * just a line in the log.
 *
 * <h2>What the stand-in does, and why not throw</h2>
 * Registering a listener on a refused event still throws (that is the honest failure: the listener would
 * never be called). But <b>dispatching</b> is not a mistake by the mod - it obtained a legitimate invoker for
 * a constant this port declares. Throwing there would break a mod that did nothing wrong, which is how a
 * missing feature turns into a crash.
 *
 * <p>So a call to the stand-in:
 * <ol>
 *   <li>logs <b>once per listener method</b> at WARN, naming the event, the method and the reason;</li>
 *   <li>returns a neutral value ({@code false}/{@code 0}/{@code null});</li>
 *   <li>counts the calls, and a shutdown summary reports every refused event that was dispatched and how
 *       often - so "silently did nothing" becomes a number in the log instead of a mystery.</li>
 * </ol>
 *
 * <p>The neutral return is a <b>divergence</b> from Fabric, and the warning says so. It is not silent: the
 * alternative was 5128 NPEs that said nothing about which event was missing.
 */
public final class RefusingInvoker {

    private static final Logger LOGGER = LoggerFactory.getLogger("Forbric/RefusingEvent");
    private static final Map<String, AtomicInteger> DISPATCHED = new ConcurrentHashMap<>();
    private static volatile boolean shutdownHook;

    private RefusingInvoker() {}

    /**
     * Creates the stand-in invoker for a refused event.
     *
     * @param listenerType the event's listener interface
     * @param eventName    the fully qualified constant name, e.g. {@code ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE}
     * @param reason       what the host is missing, stated concretely
     * @param <T>          the listener type
     * @return a non-null instance of {@code listenerType}
     */
    @SuppressWarnings("unchecked")
    public static <T> T create(Class<T> listenerType, String eventName, String reason) {
        installShutdownSummary();

        InvocationHandler handler = (proxy, method, args) -> {
            String signature = eventName + "." + method.getName();

            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> "RefusingInvoker[" + eventName + "]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                };
            }

            AtomicInteger counter = DISPATCHED.computeIfAbsent(signature, k -> new AtomicInteger());

            if (counter.incrementAndGet() == 1) {
                LOGGER.warn("[Forbric] dispatch of {} did nothing and returned a neutral value: {} is NOT"
                        + " implemented on NeoForge ({}). Listeners registered here would never be called, so"
                        + " registration throws; but a dispatch cannot throw at a mod that did nothing wrong,"
                        + " so it is counted and reported instead. This is a divergence from Fabric and the"
                        + " value is NOT what Fabric would have returned.", signature, eventName, reason);
            }

            return neutral(method.getReturnType());
        };

        return (T) Proxy.newProxyInstance(listenerType.getClassLoader(), new Class<?>[] {listenerType}, handler);
    }

    private static Object neutral(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }

        if (type == boolean.class) {
            return false;
        }

        if (type == void.class) {
            return null;
        }

        if (type == char.class) {
            return (char) 0;
        }

        if (type == long.class) {
            return 0L;
        }

        if (type == float.class) {
            return 0F;
        }

        if (type == double.class) {
            return 0D;
        }

        if (type == byte.class) {
            return (byte) 0;
        }

        if (type == short.class) {
            return (short) 0;
        }

        return 0;
    }

    private static void installShutdownSummary() {
        if (shutdownHook) {
            return;
        }

        synchronized (RefusingInvoker.class) {
            if (shutdownHook) {
                return;
            }

            shutdownHook = true;

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (DISPATCHED.isEmpty()) {
                    return;
                }

                LOGGER.warn("[Forbric] refused events that were DISPATCHED this launch (each call returned a"
                        + " neutral value and called no listener):");

                DISPATCHED.forEach((signature, count) -> LOGGER.warn("[Forbric]   {} x{}", signature, count.get()));
            }, "forbric-refusing-event-summary"));
        }
    }
}
