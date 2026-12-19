package net.fabricmc.fabric.impl.base.event;

import java.lang.reflect.Array;
import java.util.Arrays;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.impl.base.toposort.SortableNode;

/**
 * The listeners registered into one {@link ArrayBackedEvent} phase, plus that node's position
 * in the phase-ordering graph.
 *
 * <p>Package-private, like upstream. The {@code listeners} array is grown by one on each
 * registration; that is O(n) per registration and irrelevant in practice because registration
 * happens during mod initialisation and dispatch does not.
 */
final class EventPhaseData<T> extends SortableNode<EventPhaseData<T>> {
	final Identifier id;
	T[] listeners;

	@SuppressWarnings("unchecked")
	EventPhaseData(Identifier id, Class<?> listenerClass) {
		this.id = id;
		this.listeners = (T[]) Array.newInstance(listenerClass, 0);
	}

	void addListener(T listener) {
		int oldLength = listeners.length;
		listeners = Arrays.copyOf(listeners, oldLength + 1);
		listeners[oldLength] = listener;
	}

	@Override
	protected String getDescription() {
		return id.toString();
	}
}
