/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.mixin.event.lifecycle;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.MinecraftServer;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.impl.event.lifecycle.NativeEventProbe;

/**
 * The module's first mixin: dispatches {@link ServerLifecycleEvents#START_DATA_PACK_RELOAD} and
 * {@link ServerLifecycleEvents#END_DATA_PACK_RELOAD}.
 *
 * <h2>Why a mixin, and why only these two injectors</h2>
 * Every other event this module wires has a NeoForge event at the same moment, so it is dispatched
 * from {@code NativeEventBindings} with no bytecode involvement. These two do not: NeoForge
 * 26.2.0.88 posts nothing at the head of {@code MinecraftServer.reloadResources} and nothing on its
 * completion. That absence is a fact about <b>events</b>, and it was previously recorded here as a
 * fact about <b>reachability</b>. It is not one. {@code javap} on the deployed jar shows the method
 * the events need to hook:
 *
 * <pre>{@code
 * $ javap -p -classpath minecraft-patched-26.2.0.88.jar net.minecraft.server.MinecraftServer
 *   public java.util.concurrent.CompletableFuture<java.lang.Void> reloadResources(java.util.Collection<java.lang.String>);
 * }</pre>
 *
 * <p>Upstream Fabric hooks exactly that method
 * ({@code net.fabricmc.fabric.mixin.event.lifecycle.MinecraftServerMixin}, lines 100-112 of the
 * deployed Fabric API source) with {@code @At("HEAD")} and {@code @At("TAIL")}. This class ships
 * those two injectors and nothing else from that file; the other injectors upstream has in it
 * (server starting/started/stopping/stopped, ticks, level load/unload, save) are covered here by
 * NeoForge events in {@code NativeEventBindings}, which is this module's design for everything a
 * host event exists for.
 *
 * <h2>The resource manager: a {@code @Shadow} field, not a class-tweaker directive</h2>
 * Upstream reads {@code this.resources.resourceManager()}, over a field it shadows:
 * <pre>{@code @Shadow private MinecraftServer.ReloadableResources resources;}</pre>
 * The deployed jar has the same pair, measured rather than assumed:
 *
 * <pre>{@code
 * $ javap -p -classpath minecraft-patched-26.2.0.88.jar net.minecraft.server.MinecraftServer
 *   private net.minecraft.server.MinecraftServer$ReloadableResources resources;
 * $ javap -p -classpath minecraft-patched-26.2.0.88.jar 'net.minecraft.server.MinecraftServer$ReloadableResources'
 *   public final class net.minecraft.server.MinecraftServer$ReloadableResources extends java.lang.Record ...
 *   public net.minecraft.server.packs.resources.CloseableResourceManager resourceManager();
 * }</pre>
 *
 * <b>So: a {@code @Shadow}, and no class-tweaker directive.</b> The field is private and stays
 * private on this host; {@code @Shadow} is how Mixin reaches a private field of the target and it is
 * what upstream itself uses, so adding a directive would be a second mechanism for something that
 * already works, in a module that ships no class tweaker at all (measured: this module's resources
 * directory contains {@code fabric.mod.json} and nothing else). Upstream's own
 * {@code fabric-lifecycle-events-v1.classtweaker} does declare
 * {@code accessible class net/minecraft/server/MinecraftServer$ReloadableResources}, but that grant
 * is for the <b>nested record type</b>, and on this host that type is already {@code public} &mdash;
 * the directive would be a no-op here. The ACCESSOR {@code resourceManager()} is public too. The
 * only non-public member involved is the field, and {@code @Shadow} is the faithful way to say so.
 *
 * <h2>Firing point, precisely</h2>
 * <ul>
 *   <li>{@code HEAD}: before the future exists, so before any pack is opened. {@code this.resources}
 *       is still the pre-reload manager, which is what upstream hands to the listener.</li>
 *   <li>{@code TAIL}: the injection point is the method's last instruction ({@code areturn}; the
 *       deployed method ends at offset 55), and the handler attaches to the returned future with
 *       {@code handleAsync(..., this)}. The listener therefore runs after the whole chain, on the
 *       server thread ({@code MinecraftServer} is the executor), with
 *       {@code success = throwable == null}. The manager is read <b>inside</b> that callback, so on
 *       success it is the new one: {@code MinecraftServer.java:1581}
 *       ({@code this.resources = newResources;}, inside {@code thenAcceptAsync}) has already run. On
 *       failure that assignment never runs and the previous manager is passed &mdash; upstream's
 *       behaviour exactly, because the read is deferred on the same field rather than captured.</li>
 * </ul>
 *
 * <h2>The one added statement per handler</h2>
 * {@link NativeEventProbe#sourceFired(String)} is called before the dispatch. Upstream has no probe.
 * It is here because this module's ledger is the only evidence it produces that a wired event can
 * fire at all: without this call the two names would sit in the wired list with a source-fire count
 * that is structurally incapable of leaving zero, which is indistinguishable from an injector that
 * silently did not apply. The count is incremented <b>before</b> the Fabric listeners run, so a
 * listener that throws cannot make the reload look like it never happened.
 *
 * <p>The mixin config is {@code required: true} with {@code injectors.defaultRequire = 1}, so a host
 * upgrade that removes or renames {@code reloadResources} fails at <b>startup</b> rather than
 * leaving two wired-but-dead events. That is deliberate, and it is the same choice
 * {@code fabric-entity-events-v1} made for its mixins.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
	/**
	 * The server's current reloadable resources. Private on the host, which is exactly what
	 * {@code @Shadow} is for; upstream shadows the same field with the same declaration.
	 */
	@Shadow
	private MinecraftServer.ReloadableResources resources;

	/**
	 * Fires {@link ServerLifecycleEvents#START_DATA_PACK_RELOAD} at the head of
	 * {@code reloadResources}.
	 *
	 * <p>The parameter list is the target's own: {@code reloadResources(Collection<String>)} returns
	 * {@code CompletableFuture<Void>}, so the handler takes the target's single argument and then a
	 * {@link CallbackInfoReturnable}. Mixin passes the target's arguments in order from the start;
	 * anything else compiles and then fails at APPLY under {@code defaultRequire = 1}.
	 */
	@Inject(method = "reloadResources", at = @At("HEAD"))
	private void onStartDataPackReload(Collection<String> packsToEnable,
			CallbackInfoReturnable<CompletableFuture<Void>> cir) {
		NativeEventProbe.sourceFired("ServerLifecycleEvents.START_DATA_PACK_RELOAD");
		ServerLifecycleEvents.START_DATA_PACK_RELOAD.invoker()
				.startDataPackReload((MinecraftServer) (Object) this, this.resources.resourceManager());
	}

	/**
	 * Fires {@link ServerLifecycleEvents#END_DATA_PACK_RELOAD} on the completion of
	 * {@code reloadResources}.
	 *
	 * <p>Same parameter list as {@link #onStartDataPackReload}, for the same reason. The listener is
	 * invoked from the future's {@code handleAsync} callback, i.e. after the reload chain has
	 * finished or failed, never before.
	 */
	@Inject(method = "reloadResources", at = @At("TAIL"))
	private void onEndDataPackReload(Collection<String> packsToEnable,
			CallbackInfoReturnable<CompletableFuture<Void>> cir) {
		cir.getReturnValue().handleAsync((value, throwable) -> {
			NativeEventProbe.sourceFired("ServerLifecycleEvents.END_DATA_PACK_RELOAD");
			ServerLifecycleEvents.END_DATA_PACK_RELOAD.invoker()
					.endDataPackReload((MinecraftServer) (Object) this, this.resources.resourceManager(),
							throwable == null);
			return value;
		}, (MinecraftServer) (Object) this);
	}

	/**
	 * Fires {@link ServerLifecycleEvents#BEFORE_SAVE} at the head of {@code saveAllChunks}.
	 *
	 * <p>Wired 2026-10-24. The module refused this pair until now, and the refusal text was half right:
	 * NeoForge really has no <b>event</b> around {@code saveAllChunks}. It does have the <b>method</b>
	 * ({@code public boolean saveAllChunks(boolean, boolean, boolean)}), which is exactly what a mixin
	 * needs, and this class already existed in the module for the reload pair. So the two extra injectors
	 * cost one method each: no new class, no new config, no new access-transformer line.
	 *
	 * <p>Parameters are the target's, in order: {@code suppressLog}, {@code flush}, {@code forced}. The
	 * event passes {@code flush} and {@code forced} through, which is what upstream's listener receives.
	 */
	@Inject(method = "saveAllChunks", at = @At("HEAD"))
	private void onBeforeSave(boolean suppressLog, boolean flush, boolean forced,
			CallbackInfoReturnable<Boolean> cir) {
		NativeEventProbe.sourceFired("ServerLifecycleEvents.BEFORE_SAVE");
		ServerLifecycleEvents.BEFORE_SAVE.invoker()
				.onBeforeSave((MinecraftServer) (Object) this, flush, forced);
	}

	/** Fires {@link ServerLifecycleEvents#AFTER_SAVE} on the same method's return. */
	@Inject(method = "saveAllChunks", at = @At("RETURN"))
	private void onAfterSave(boolean suppressLog, boolean flush, boolean forced,
			CallbackInfoReturnable<Boolean> cir) {
		NativeEventProbe.sourceFired("ServerLifecycleEvents.AFTER_SAVE");
		ServerLifecycleEvents.AFTER_SAVE.invoker()
				.onAfterSave((MinecraftServer) (Object) this, flush, forced);
	}
}
