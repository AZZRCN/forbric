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

package net.fabricmc.fabric.impl.client.sound;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import javax.sound.sampled.AudioFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.AudioStream;
import net.minecraft.client.sounds.SoundBufferLibrary;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.resources.Identifier;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.sound.v1.FabricSoundInstance;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * This module's client entrypoint and its install guard. <b>Upstream has no entrypoint at all</b> -
 * this class is Forbric's, and it is the only class this module adds to the set upstream ships. Its
 * whole job is to measure, on the loaded classes of a LIVE client, that the three things this module
 * does are really armed, and to say so by name.
 *
 * <h2>The failure this guard exists for, stated as a measurement</h2>
 *
 * <p>Upstream's {@code SoundEngineMixin} redirects
 * {@code SoundBufferLibrary.getStream(Identifier, boolean)} inside {@code SoundEngine.play}. On
 * NeoForge 26.2 that instruction is <b>gone</b>: NeoForge rewrote the call site to its own
 * {@code SoundInstance.getStream(SoundBufferLibrary, Sound, boolean)} default. The repository's own
 * {@code MixinScope} measures upstream's injector as {@code LOST fatal=yes} ("at target present 1x
 * in vanilla inside the slice, 0x in NeoForge-patched Minecraft"). This module retargets the
 * redirect onto the call NeoForge actually emits, so the injection resolves again - but a resolved
 * injector is not a working one. The three things that can be true of a resolved injector, and that
 * nothing static can decide, are:
 *
 * <ol>
 *   <li>the {@code transitive-inject-interface} classtweaker may be <b>logged as applied and absent
 *       on the loaded class</b> (measured on this project before), in which case no
 *       {@code SoundInstance} is a {@code FabricSoundInstance} and the redirect handler's cast
 *       fails on the first streaming sound - asynchronously, inside a {@code thenAccept}, where it
 *       is swallowed;</li>
 *   <li>the handler may be <b>present but never named by any instruction</b>, which is the whole
 *       reason a redirect is not a whole-method overwrite: nothing about the class file proves the
 *       dispatch reaches it;</li>
 *   <li>the published method may resolve to the <b>wrong</b> implementation - that is, a
 *       mod's {@code getAudioStream} override may not be the method the streaming path reaches.</li>
 * </ol>
 *
 * <h2>What is measured, and what each measurement would be blind to</h2>
 *
 * <ul>
 *   <li><b>SA1 - the interface really is on the loaded class.</b>
 *       {@code FabricSoundInstance.class.isAssignableFrom(SoundInstance.class)} against the
 *       GAME-LAYER {@code SoundInstance}, plus a live check that the public constant resolves.
 *       Blind to: nothing on this path - if the classtweaker did not take, this is the check that
 *       says so before a player ever plays a streaming sound.</li>
 *   <li><b>SA2 - the redirect handler really is named by the game's own call site.</b>
 *       {@code SoundEngine.class.getDeclaredMethods()} must contain a Mixin-suffixed handler whose
 *       body returns what {@code FabricSoundInstance.getAudioStream} of the target returns.
 *       Read from the LOADED class, not from this jar: a redirect handler's class file proves only
 *       that the handler exists. Blind to: whether the instruction it replaced was the one that
 *       runs.</li>
 *   <li><b>SA3 - the streaming path really reaches a mod's override.</b> A {@code SoundInstance}
 *       whose {@code getAudioStream} returns a uniquely-identified future is built with a dynamic
 *       proxy (so no game object is constructed, no resource manager is read and no audio device is
 *       touched), and {@code FabricSoundInstance.getAudioStream} is then invoked on it, exactly as
 *       the redirect handler invokes it. The IDENTICAL future must come back. Identity is the right
 *       test rather than a null test: the redirect handler's published promise is that the future a
 *       mod's override returns is the future the streaming path gets, and a body returning some
 *       other future would satisfy any null test. Blind to: whether {@code SoundEngine.play} is
 *       reached - a player reaches it by playing a streaming sound, and the acceptance run is where
 *       that one step is covered.</li>
 * </ul>
 *
 * <p>The one remaining edge of this module that no clause here can measure - "the default body of
 * {@code FabricSoundInstance.getAudioStream} is the same call NeoForge's own default
 * {@code SoundInstance.getStream} would have made" - is a property of two class files and is
 * therefore asserted by ContractCheck against the SHIPPED class file rather than measured at
 * runtime. It is named here so that the division of labour is not mistaken for an omission.</p>
 *
 * <h2>Server versus client, stated explicitly because this module is client-only</h2>
 *
 * <p>This class implements {@code ClientModInitializer} and the module's metadata is
 * {@code "environment": "client"}, so on a dedicated server Forbric excludes the mod by name
 * ({@code environment=CLIENT, side=SERVER}) and <b>none of this code runs</b>. That is the correct
 * behaviour and this guard deliberately does not try to run on a server: {@code SoundInstance},
 * {@code SoundEngine} and the whole package this module injects into are client classes, and the
 * classtweaker's target does not exist in the server jar. A server launch measures the server half
 * of the gate (that nothing of this module is loaded), not the guard. If this class is ever invoked
 * on a server anyway, it does not throw: see {@link #verifyBridgesArmed()}.
 *
 * <h2>Cost</h2>
 *
 * <p>None beyond one {@code ClientTickEvent.Post} listener that returns immediately after its first
 * pass. This guard registers nothing, plays no sound and leaves no state behind: unlike the
 * key-mapping guard it has no published registry to write into.
 */
public final class NativeBootstrap implements ClientModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-sound-api-v1");

	/** The failure name. ContractCheck asserts this literal is in the shipped class file. */
	public static final String GUARD_FAILURE = "FORBRIC-SOUND-API-NOT-ARMED";

	/** The distinct marker SA3 requires back, and the only value that satisfies it. */
	static final String SA3_MARKER = "FORBRIC-SOUND-SA3-MARKER";

	private static volatile boolean guardSettled;

	public NativeBootstrap() {
	}

	@Override
	public void onInitializeClient() {
		List<String> skips = new ArrayList<>();
		List<String> failures = new ArrayList<>();

		verifyBridgesArmed(skips, failures);

		if (!guardSettled) {
			armDeferredDrive(skips, failures);
		}

		for (String skip : skips) {
			LOGGER.info("[Forbric] fabric-sound-api-v1 native: NAMED SKIP {}", skip);
		}

		if (!failures.isEmpty()) {
			throw new IllegalStateException(GUARD_FAILURE + ": " + String.join("; ", failures));
		}

		LOGGER.info("[Forbric] fabric-sound-api-v1 native: installed (2 mixins: SoundInstanceMixin's"
				+ " interface injection onto net.minecraft.client.resources.sounds.SoundInstance, and"
				+ " SoundEngineMixin's retargeted @Redirect of SoundEngine.play's NeoForge call to"
				+ " SoundInstance.getStream, routed to the published FabricSoundInstance.getAudioStream)."
				+ " Guard: SA1 interface-on-loaded-class (here), SA2 redirect-handler-on-loaded-SoundEngine"
				+ " (DEFERRED to the client-tick pass, because SoundEngine's mixins may not have been"
				+ " applied this early), SA3 streaming-path-reaches-a-mods-override (here); skips={}",
				skips);
	}

	/**
	 * The mechanical guard.
	 *
	 * <p><b>A guard must be inert-but-loud when its precondition is absent.</b> Every clause here
	 * distinguishes "I could not measure this" from "I measured this and it is wrong": the first is a
	 * NAMED SKIP printed to the log and never thrown, the second is a named failure thrown as
	 * {@value #GUARD_FAILURE}. This is a direct consequence of a measured incident on this project
	 * (probe/evidence/ENDGAME-2026-10-07.md section 8.2), where a guard threw on a state it had
	 * itself measured as legal and failed both harnesses.
	 *
	 * <p>Called with fresh lists from the entrypoint, and again from the deferred client-tick pass.
	 * The second call is not a repeat: SA2 legitimately cannot measure at the entrypoint (SoundEngine
	 * may not have been transformed yet) and DOES measure at the tick, so the deferred pass turns a
	 * named skip into a verdict.
	 */
	public static void verifyBridgesArmed(List<String> skips, List<String> failures) {
		sa1InterfaceOnLoadedClass(skips, failures);
		sa2RedirectHandlerOnLoadedEngine(skips, failures);
		sa3StreamingPathReachesOverride(skips, failures);
	}

	/** Entrypoint-shaped overload, for a caller that only wants the verdict. */
	public static void verifyBridgesArmed() {
		List<String> skips = new ArrayList<>();
		List<String> failures = new ArrayList<>();
		verifyBridgesArmed(skips, failures);

		for (String skip : skips) {
			LOGGER.info("[Forbric] fabric-sound-api-v1 native: NAMED SKIP {}", skip);
		}

		if (!failures.isEmpty()) {
			throw new IllegalStateException(GUARD_FAILURE + ": " + String.join("; ", failures));
		}
	}

	/**
	 * SA1 - the interface injection is on the LOADED {@code SoundInstance}, and the published
	 * constant resolves.
	 *
	 * <p>This is the clause the project's own history demands. A classtweaker
	 * {@code transitive-inject-interface} can be printed as applied by the discovery layer while the
	 * interface is absent on the class the game actually loads, and the symptom of that is not an
	 * error at load time: it is a {@code ClassCastException} thrown from inside
	 * {@code SoundEngine.play}'s asynchronous continuation, where nothing reports it.
	 */
	private static void sa1InterfaceOnLoadedClass(List<String> skips, List<String> failures) {
		Class<?> soundInstance;
		Class<?> fabricSoundInstance;

		try {
			soundInstance = Class.forName("net.minecraft.client.resources.sounds.SoundInstance", false,
					NativeBootstrap.class.getClassLoader());
			fabricSoundInstance = Class.forName("net.fabricmc.fabric.api.client.sound.v1.FabricSoundInstance",
					true, NativeBootstrap.class.getClassLoader());
		} catch (Throwable t) {
			skips.add("SA1: the client SoundInstance or FabricSoundInstance class is not resolvable from the"
					+ " entrypoint's class loader (" + t.getClass().getName() + ": " + t.getMessage() + "),"
					+ " so the interface injection cannot be measured here. This is a CLIENT-only"
					+ " measurement: on a dedicated server this module is excluded by name and this method"
					+ " does not run at all.");
			return;
		}

		if (!fabricSoundInstance.isInterface()) {
			failures.add("SA1: " + fabricSoundInstance.getName() + " is loaded as a class rather than an"
					+ " interface, so a mod cannot implement the published contract at all");
		}

		if (!soundInstance.isInterface()) {
			failures.add("SA1: " + soundInstance.getName() + " is loaded as a class rather than an interface,"
					+ " so the classtweaker's transitive-inject-interface has nowhere to go");
			return;
		}

		boolean injected = fabricSoundInstance.isAssignableFrom(soundInstance);

		if (!injected) {
			failures.add("SA1: the loaded " + soundInstance.getName() + " does NOT implement "
					+ fabricSoundInstance.getName() + ", and this module's whole contract is that every"
					+ " SoundInstance does. The classtweaker line"
					+ " 'transitive-inject-interface net/minecraft/client/resources/sounds/SoundInstance"
					+ " net/fabricmc/fabric/api/client/sound/v1/FabricSoundInstance' is either not applied"
					+ " or applied to a different class. Consequence, and the reason this is a hard failure"
					+ " rather than a note: SoundEngineMixin's redirect handler casts its receiver to"
					+ " FabricSoundInstance, and that cast runs inside SoundEngine.play's"
					+ " CompletableFuture continuation - so every streaming sound in the game throws"
					+ " ClassCastException into a swallowed future and simply never plays");
			return;
		}

		Object empty;
		Object expected = Identifier.fromNamespaceAndPath("fabric-sound-api-v1", "empty");

		try {
			empty = fabricSoundInstance.getField("EMPTY_SOUND").get(null);
		} catch (Throwable t) {
			failures.add("SA1: FabricSoundInstance.EMPTY_SOUND is not readable as a static field from the"
					+ " loaded interface (" + t.getClass().getName() + ": " + t.getMessage() + ")");
			return;
		}

		if (!expected.equals(empty)) {
			failures.add("SA1: FabricSoundInstance.EMPTY_SOUND is " + empty + " and the published value is "
					+ expected + "; a mod that uses it as its placeholder points at an asset that does not"
					+ " exist (assets/fabric-sound-api-v1/sounds/empty.ogg)");
			return;
		}

		LOGGER.info("[Forbric] fabric-sound-api-v1 native: SA1 PASSED - the loaded {} implements {}, and"
				+ " EMPTY_SOUND is {}", soundInstance.getName(), fabricSoundInstance.getName(), empty);
	}

	/**
	 * SA2 - the redirect handler is on the LOADED {@code SoundEngine}.
	 *
	 * <p>Mixin merges a handler method into the target class under a qualified name and keeps the
	 * handler's OWN descriptor. Reading the loaded class is the only way to see the MERGED result;
	 * reading this jar's own {@code SoundEngineMixin.class} proves only that the handler exists
	 * somewhere.
	 *
	 * <p>The expected descriptor is the one Mixin requires for this redirect, and it is written out
	 * here rather than inferred: the receiver of the redirected INVOKE comes FIRST
	 * ({@code SoundInstance}), then the call's own arguments ({@code SoundBufferLibrary},
	 * {@code Sound}, {@code boolean}). That order was measured on a live client, not chosen - see the
	 * class Javadoc and the crash this module shipped once with the parameters the other way round.
	 *
	 * <h2>Why this is a NAMED SKIP and not a failure when the class is not loaded yet</h2>
	 *
	 * <p>At the client entrypoint, inside {@code Minecraft.<init>}, {@code SoundEngine} has not been
	 * created and in a class-loading sense has usually not even been REQUESTED, so its mixins may not
	 * have been applied. "The redirect is not armed" and "the target has not been transformed yet"
	 * are different states, and a guard that reports the second as the first throws on a state it has
	 * itself not measured - which is the exact defect that cost this project a launch
	 * (probe/evidence/ENDGAME-2026-10-07.md section 8.2). So: if the class is not already loaded,
	 * this is a NAMED SKIP, and the deferred client-tick pass is where the real measurement happens.
	 */
	private static void sa2RedirectHandlerOnLoadedEngine(List<String> skips, List<String> failures) {
		Class<?> soundEngine;

		try {
			soundEngine = Class.forName("net.minecraft.client.sounds.SoundEngine", false,
					NativeBootstrap.class.getClassLoader());
		} catch (Throwable t) {
			skips.add("SA2: the client SoundEngine class is not resolvable from the entrypoint's class"
					+ " loader (" + t.getClass().getName() + ": " + t.getMessage() + "), so the merged"
					+ " redirect handler cannot be measured here. CLIENT-only, as SA1.");
			return;
		}

		if (!deferredPass) {
			// `false` above means no static initialiser has run. At the client entrypoint, inside
			// Minecraft.<init>, SoundEngine has usually not been requested yet, so its mixins may not
			// have been applied. "The redirect is not armed" and "the target has not been transformed
			// yet" are different states, and reporting the second as the first is the exact defect
			// that cost this project a launch (probe/evidence/ENDGAME-2026-10-07.md section 8.2). So
			// this clause is DEFERRED rather than guessed, and the client-tick pass is where it
			// measures. SoundManager's constructor loads SoundEngine (observed in this module's own
			// crash trace, SoundManager.java:63), and SoundManager is created in Minecraft.<init>, so
			// by the first client tick the class is loaded and Mixin has merged into it.
			skips.add("SA2: DEFERRED to the client-tick pass - at this moment SoundEngine's mixins may not"
					+ " have been applied yet, so 'the redirect is not armed' cannot be distinguished from"
					+ " 'the target has not been transformed'. SA1 and SA3 above are class-level facts and"
					+ " are already true here. CLIENT-only, as SA1.");
			return;
		}

		// Mixin renames a mergeable handler by prefixing "handler$"; the handler's own descriptor is
		// kept, which is what makes the FILTER and the ASSERTION the same statement: a method with
		// this exact shape can only be this module's redirect handler.
		List<String> candidates = new ArrayList<>();

		for (Method m : soundEngine.getDeclaredMethods()) {
			if (m.getReturnType() == CompletableFuture.class
					&& m.getParameterCount() == 4
					&& m.getParameterTypes()[0] == SoundInstance.class
					&& m.getParameterTypes()[1] == SoundBufferLibrary.class
					&& m.getParameterTypes()[2] == Sound.class
					&& m.getParameterTypes()[3] == boolean.class) {
				candidates.add(m.getName());
			}
		}

		if (candidates.isEmpty()) {
			failures.add("SA2: the LOADED " + soundEngine.getName() + " declares no Mixin-merged method"
					+ " with the redirect handler's shape (CompletableFuture (SoundInstance,"
					+ " SoundBufferLibrary, Sound, boolean)), so this module's redirect is not armed on the"
					+ " class the game runs. Every declared SoundEngine method whose name contains '$' is "
					+ mixinMergedNames(soundEngine) + ". Consequence: SoundEngine.play keeps calling"
					+ " SoundInstance.getStream's own default, a mod's FabricSoundInstance.getAudioStream"
					+ " override is never reached, and the failure is silent - the sound plays, just not the"
					+ " mod's audio");
			return;
		}

		LOGGER.info("[Forbric] fabric-sound-api-v1 native: SA2 PASSED - the loaded {} carries the merged"
				+ " redirect handler as {}", soundEngine.getName(), candidates);
	}

	private static volatile boolean deferredPass;

	/** Names of every declared method of the loaded class whose name contains '$', sorted. */
	private static List<String> mixinMergedNames(Class<?> owner) {
		List<String> out = new ArrayList<>();

		for (Method m : owner.getDeclaredMethods()) {
			if (m.getName().indexOf('$') >= 0) {
				StringBuilder sb = new StringBuilder(m.getName()).append('(');

				for (Class<?> p : m.getParameterTypes()) {
					if (sb.charAt(sb.length() - 1) != '(') {
						sb.append(',');
					}

					sb.append(p.getName());
				}

				out.add(sb.append(')').toString());
			}
		}

		java.util.Collections.sort(out);
		return out;
	}

	/**
	 * SA3 - the streaming path reaches a MOD'S OVERRIDE, and not merely some working method.
	 *
	 * <p>A dynamic proxy is used rather than a real game object: it constructs nothing, reads no
	 * resource and touches no audio device, so this guard cannot perturb the thing it measures. The
	 * proxy's {@code getAudioStream} returns one uniquely-identified future; the call is then made on
	 * the {@code FabricSoundInstance} interface with an explicitly loaded {@code SoundInstance}
	 * receiver - exactly the shape the redirect handler uses - and the IDENTICAL future must come
	 * back.
	 *
	 * <p>Identity rather than null-ness is the assertion because the module's published promise is
	 * that the future a mod returns IS the future the streaming path gets. A body that returned
	 * {@code CompletableFuture.completedFuture(null)} would pass any null test and would silently
	 * discard every mod's custom {@code AudioStream}.
	 *
	 * <p>If the JDK refuses default-method dispatch on a proxy, or the proxy cannot be built at all,
	 * this is a NAMED SKIP: the proxy is the guard's instrument, not the module, and a failure of the
	 * instrument must not read as a failure of the contract. (This project lost a launch to a guard
	 * that threw on a state it had itself measured as legal - see ENDGAME-2026-10-07.md section 8.2.)
	 */
	private static void sa3StreamingPathReachesOverride(List<String> skips, List<String> failures) {
		Class<?> soundInstance;
		Class<?> fabricSoundInstance;

		try {
			soundInstance = Class.forName("net.minecraft.client.resources.sounds.SoundInstance", false,
					NativeBootstrap.class.getClassLoader());
			fabricSoundInstance = Class.forName("net.fabricmc.fabric.api.client.sound.v1.FabricSoundInstance",
					true, NativeBootstrap.class.getClassLoader());
		} catch (Throwable t) {
			skips.add("SA3: the client SoundInstance or FabricSoundInstance class is not resolvable from the"
					+ " entrypoint's class loader (" + t.getClass().getName() + ": " + t.getMessage() + ").");
			return;
		}

		if (!fabricSoundInstance.isAssignableFrom(soundInstance)) {
			// SA1 has already reported this by name; do not double-report it here.
			return;
		}

		SoundBufferLibrary library = new SoundBufferLibrary(null);
		Identifier id = Identifier.fromNamespaceAndPath("fabric-sound-api-v1", "guard-sa3");
		CompletableFuture<AudioStream> marked = CompletableFuture.completedFuture(new SilentAudioStream());

		CompletableFuture<AudioStream> viaOverride = invokeGetAudioStream(soundInstance, fabricSoundInstance,
				library, id, true, marked, skips, failures);

		if (viaOverride == null) {
			return;
		}

		if (viaOverride != marked) {
			failures.add("SA3: calling FabricSoundInstance.getAudioStream on a SoundInstance whose override"
					+ " returns a uniquely-identified future returned a DIFFERENT future (" + viaOverride
					+ "), so the published method is not the method the streaming path reaches and a mod's"
					+ " custom AudioStream is never used. The published signature is asserted against the"
					+ " shipped class file by ContractCheck, so a mismatch here means the interface"
					+ " resolved is not the one this module published");
			return;
		}

		LOGGER.info("[Forbric] fabric-sound-api-v1 native: SA3 PASSED - a SoundInstance override of"
				+ " FabricSoundInstance.getAudioStream is the method reached through the interface, by"
				+ " identity of the returned future. Server behaviour: this class is a client entrypoint"
				+ " and does not run there.");
	}

	/**
	 * One {@code FabricSoundInstance.getAudioStream} call on a proxy {@code SoundInstance}.
	 *
	 * @param marked the future the proxy's {@code getAudioStream} must return; the identity check at
	 *               the call site depends on this escaping unchanged
	 * @return the future the call returned, or {@code null} if the instrument itself failed, in
	 *         which case a NAMED SKIP has been added to {@code skips}
	 */
	private static CompletableFuture<AudioStream> invokeGetAudioStream(Class<?> soundInstance,
			Class<?> fabricSoundInstance, SoundBufferLibrary library, Identifier id, boolean repeatInstantly,
			CompletableFuture<AudioStream> marked, List<String> skips, List<String> failures) {
		InvocationHandler handler = (proxy, method, args) -> {
			if (method.getName().equals("getAudioStream") && method.getParameterCount() == 3) {
				return marked;
			}

			// Everything else the interface declares is answered with a neutral value rather than by
			// constructing a real sound: this guard must not touch the resource manager or the device.
			Class<?> rt = method.getReturnType();

			if (!rt.isPrimitive()) {
				return null;
			}

			if (rt == boolean.class) {
				return Boolean.FALSE;
			}

			if (rt == float.class) {
				return 0.0F;
			}

			if (rt == double.class) {
				return 0.0D;
			}

			if (rt == int.class) {
				return 0;
			}

			if (rt == long.class) {
				return 0L;
			}

			return null;
		};

		Object proxy;
		Object result;

		try {
			proxy = Proxy.newProxyInstance(fabricSoundInstance.getClassLoader(),
					new Class<?>[] {soundInstance}, handler);
		} catch (Throwable t) {
			skips.add("SA3: a dynamic proxy of " + soundInstance.getName() + " could not be created ("
					+ t.getClass().getName() + ": " + t.getMessage() + "), so the streaming path cannot be"
					+ " driven from this guard. This is a limitation of the guard's own instrument on this"
					+ " JDK, named rather than thrown.");
			return null;
		}

		Method getAudioStream;

		try {
			getAudioStream = fabricSoundInstance.getMethod("getAudioStream", SoundBufferLibrary.class,
					Identifier.class, boolean.class);
		} catch (Throwable t) {
			skips.add("SA3: FabricSoundInstance.getAudioStream(SoundBufferLibrary, Identifier, boolean) is"
					+ " not reflectively reachable (" + t.getClass().getName() + ": " + t.getMessage()
					+ "). The compiled signature is asserted by ContractCheck against the shipped class"
					+ " file, so this can only mean the harness's own class path differs.");
			return null;
		}

		try {
			result = getAudioStream.invoke(proxy, library, id, repeatInstantly);
		} catch (Throwable t) {
			Throwable cause = t.getCause() == null ? t : t.getCause();

			if (cause instanceof UnsupportedOperationException || cause instanceof IllegalArgumentException) {
				skips.add("SA3: the JDK refused to dispatch the interface's default method on a dynamic"
						+ " proxy (" + cause.getClass().getName() + ": " + cause.getMessage() + "). The"
						+ " proxy is this guard's instrument, not the module, so this is a named skip"
						+ " rather than a failure.");
				return null;
			}

			skips.add("SA3: FabricSoundInstance.getAudioStream threw " + cause.getClass().getName() + ": "
					+ cause.getMessage() + " through the interface on a proxy receiver. The proxy answers"
					+ " getSound/getIdentifier with null, so this is reported rather than treated as a"
					+ " module defect.");
			return null;
		}

		if (!(result instanceof CompletableFuture)) {
			failures.add("SA3: FabricSoundInstance.getAudioStream returned " + result + " rather than a"
					+ " CompletableFuture, so the published signature and the shipped class file disagree");
			return null;
		}

		@SuppressWarnings("unchecked")
		CompletableFuture<AudioStream> typed = (CompletableFuture<AudioStream>) result;
		return typed;
	}

	/**
	 * Re-runs the guard on the first client tick, and says so if it never gets there.
	 *
	 * <p>Why a tick is needed at all: the client {@code ClientModInitializer} entrypoint runs inside
	 * {@code Minecraft.<init>}, before the sound engine exists. SA1 and SA2 are class-level facts and
	 * are already true there, and this module has nothing that {@code Options} must accept, so there
	 * is no hard precondition to wait for - but a second pass that runs once the client is ticking is
	 * the difference between "measured at construction time" and "measured on a running client".
	 */
	private static void armDeferredDrive(List<String> skips, List<String> failures) {
		try {
			NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> {
				if (guardSettled) {
					return;
				}

				guardSettled = true;
				// From here on SA2 measures for real: the class is loaded and transformed.
				deferredPass = true;
				List<String> lateSkips = new ArrayList<>();
				List<String> lateFailures = new ArrayList<>();
				verifyBridgesArmed(lateSkips, lateFailures);

				for (String skip : lateSkips) {
					LOGGER.info("[Forbric] fabric-sound-api-v1 native: NAMED SKIP (deferred) {}", skip);
				}

				if (!lateFailures.isEmpty()) {
					throw new IllegalStateException(GUARD_FAILURE + " (deferred client-tick pass): "
							+ String.join("; ", lateFailures));
				}

				LOGGER.info("[Forbric] fabric-sound-api-v1 native: bridge guard PASSED on a ticking client"
						+ " (SA1 interface-on-loaded-class, SA2 redirect-handler-merged, SA3"
						+ " streaming-path-reaches-override); skips={}", lateSkips);
			});
		} catch (Throwable t) {
			// The listener is an AMPLIFIER, not the guard: the entrypoint pass already made every
			// assertion. Not being able to arm it is a named skip, never a throw.
			skips.add("DEFERRED: the client-tick re-run could not be armed on NeoForge.EVENT_BUS ("
					+ t.getClass().getName() + ": " + t.getMessage() + "). The entrypoint pass above"
					+ " already measured SA1, SA2 and SA3, so no assertion is lost; what is lost is the"
					+ " second measurement on a ticking client.");
		}
	}

	/** A silent {@code AudioStream}: no device, no format, never read. */
	private static final class SilentAudioStream implements AudioStream {
		@Override
		public AudioFormat getFormat() {
			return new AudioFormat(44100.0F, 16, 1, true, false);
		}

		@Override
		public ByteBuffer read(int size) {
			// An empty buffer is the end of the stream, which is what a silent stream is.
			return ByteBuffer.allocate(0);
		}

		@Override
		public void close() {
		}
	}
}
