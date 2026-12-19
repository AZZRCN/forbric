package net.fabricmc.fabric.api.networking.v1;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import net.minecraft.network.FriendlyByteBuf;

/**
 * Factory methods for {@link FriendlyByteBuf}.
 *
 * <h2>Why these exist at all</h2>
 * {@code FriendlyByteBuf}'s constructor takes a netty {@link ByteBuf}, which upstream reaches
 * through an accessor mixin. In Minecraft 26.2 the constructor is <b>public</b>, so no mixin is
 * needed and the methods are reproduced directly. That is a coincidence of the deployed version,
 * not an assumption: it is verified by the fact that this class compiles against the deployed
 * patched jar.
 */
public final class FriendlyByteBufs {

	private FriendlyByteBufs() {
	}

	public static FriendlyByteBuf empty() {
		return new FriendlyByteBuf(Unpooled.EMPTY_BUFFER);
	}

	public static FriendlyByteBuf create() {
		return new FriendlyByteBuf(Unpooled.buffer());
	}

	public static FriendlyByteBuf readBytes(ByteBuf buf, int bytes) {
		return new FriendlyByteBuf(buf.readBytes(bytes));
	}

	public static FriendlyByteBuf readSlice(ByteBuf buf, int bytes) {
		return new FriendlyByteBuf(buf.readSlice(bytes));
	}

	public static FriendlyByteBuf readRetainedSlice(ByteBuf buf, int bytes) {
		return new FriendlyByteBuf(buf.readRetainedSlice(bytes));
	}

	public static FriendlyByteBuf copy(ByteBuf buf) {
		return new FriendlyByteBuf(buf.copy());
	}

	public static FriendlyByteBuf copy(ByteBuf buf, int index, int length) {
		return new FriendlyByteBuf(buf.copy(index, length));
	}

	public static FriendlyByteBuf slice(ByteBuf buf) {
		return new FriendlyByteBuf(buf.slice());
	}

	public static FriendlyByteBuf retainedSlice(ByteBuf buf) {
		return new FriendlyByteBuf(buf.retainedSlice());
	}

	public static FriendlyByteBuf slice(ByteBuf buf, int index, int length) {
		return new FriendlyByteBuf(buf.slice(index, length));
	}

	public static FriendlyByteBuf retainedSlice(ByteBuf buf, int index, int length) {
		return new FriendlyByteBuf(buf.retainedSlice(index, length));
	}

	public static FriendlyByteBuf duplicate(ByteBuf buf) {
		return new FriendlyByteBuf(buf.duplicate());
	}

	public static FriendlyByteBuf retainedDuplicate(ByteBuf buf) {
		return new FriendlyByteBuf(buf.retainedDuplicate());
	}
}
