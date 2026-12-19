package net.fabricmc.fabric.impl.base.event;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Function;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;

/**
 * The registry behind {@link net.fabricmc.fabric.api.event.EventFactory}, and the validation
 * helpers {@code createWithPhases} needs.
 *
 * <h2>Why the event registry exists at all</h2>
 * {@link net.fabricmc.fabric.api.event.EventFactory#invalidate()} is deprecated but still part
 * of the published surface (present in the deployed {@code fabric-api-base:2.0.4+ece063239c}
 * jar, verified with {@code javap}), so it must work rather than throw. It means "rebuild every
 * invoker this factory ever produced", which requires keeping a reference to each event.
 *
 * <h2>Weak, not strong — and not Guava</h2>
 * Upstream keeps this set with Guava's {@code MapMaker().weakKeys()}. Guava is not on this
 * module's compile class path and adding it would make the module depend on the host's
 * library set for no functional gain: {@link WeakHashMap} gives the same guarantee (an entry
 * disappears once nothing else references the key), and {@link Collections#synchronizedMap}
 * gives the same thread safety because registration happens on mod-init threads and
 * {@code invalidate()} can be called from anywhere. Guava is not used anywhere in this module.
 */
public final class EventFactoryImpl {

	private static final Map<ArrayBackedEvent<?>, Boolean> ARRAY_BACKED_EVENTS =
			Collections.synchronizedMap(new WeakHashMap<>());

	private EventFactoryImpl() {
	}

	/**
	 * Rebuild the invoker of every event this factory created.
	 *
	 * <p>The iteration is over a snapshot of the map's keys because {@code update()} can, in
	 * principle, run arbitrary listener-factory code; mutating a {@link WeakHashMap} while
	 * iterating it is documented to produce arbitrary behaviour.
	 */
	public static void invalidate() {
		ArrayBackedEvent<?>[] events;

		synchronized (ARRAY_BACKED_EVENTS) {
			events = ARRAY_BACKED_EVENTS.keySet().toArray(new ArrayBackedEvent<?>[0]);
		}

		for (ArrayBackedEvent<?> event : events) {
			event.update();
		}
	}

	public static <T> Event<T> createArrayBacked(Class<? super T> type, Function<T[], T> invokerFactory) {
		ArrayBackedEvent<T> event = new ArrayBackedEvent<>(type, invokerFactory);
		ARRAY_BACKED_EVENTS.put(event, Boolean.TRUE);
		return event;
	}

	/** @throws IllegalArgumentException if {@code defaultPhases} does not contain {@link Event#DEFAULT_PHASE} */
	public static void ensureContainsDefault(Identifier[] defaultPhases) {
		for (Identifier id : defaultPhases) {
			if (id.equals(Event.DEFAULT_PHASE)) {
				return;
			}
		}

		throw new IllegalArgumentException("The event phases must contain Event.DEFAULT_PHASE.");
	}

	/** @throws IllegalArgumentException on the first repeated phase identifier */
	public static void ensureNoDuplicates(Identifier[] defaultPhases) {
		for (int i = 0; i < defaultPhases.length; ++i) {
			for (int j = i + 1; j < defaultPhases.length; ++j) {
				if (defaultPhases[i].equals(defaultPhases[j])) {
					throw new IllegalArgumentException("Duplicate event phase: " + defaultPhases[i]);
				}
			}
		}
	}
}
