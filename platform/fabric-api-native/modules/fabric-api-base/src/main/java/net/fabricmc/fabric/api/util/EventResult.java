package net.fabricmc.fabric.api.util;

import com.mojang.serialization.Codec;

import net.minecraft.util.StringRepresentable;

/**
 * Represents a result of an event that controls execution of some action.
 *
 * <p>{@link #getSerializedName()} is part of the contract, not a convenience: the enum is a
 * {@link StringRepresentable} and its {@link #CODEC} round-trips through these strings, so a
 * datapack or a network payload written by a mod on Fabric must decode identically here.
 */
public enum EventResult implements StringRepresentable {
	/**
	 * Prevents further event handling, while allowing related action.
	 */
	ALLOW("allow"),
	/**
	 * Continues execution of further events. In case of being returned by a final callback, it
	 * might either act the same as ALLOW or execute additional logic to determine the outcome.
	 */
	PASS("pass"),
	/**
	 * Prevents further event handling, while also preventing related action.
	 */
	DENY("deny");

	public static final Codec<EventResult> CODEC = StringRepresentable.fromEnum(EventResult::values);

	private final String name;

	/**
	 * Checks whatever action should be allowed.
	 *
	 * @return true if it's allowed, otherwise false.
	 */
	public boolean allowAction() {
		return this != DENY;
	}

	/**
	 * Checks whatever action should be allowed, with custom return value for
	 * {@link EventResult#PASS}.
	 *
	 * @param passResult what {@link #PASS} means for this call site
	 * @return true if it's allowed, otherwise false.
	 */
	public boolean allowAction(boolean passResult) {
		return switch (this) {
		case PASS -> passResult;
		case ALLOW -> true;
		case DENY -> false;
		};
	}

	/**
	 * Value of this enum as string.
	 *
	 * @return lowercase name of the value.
	 */
	@Override
	public String getSerializedName() {
		return this.name;
	}

	EventResult(String name) {
		this.name = name;
	}
}
