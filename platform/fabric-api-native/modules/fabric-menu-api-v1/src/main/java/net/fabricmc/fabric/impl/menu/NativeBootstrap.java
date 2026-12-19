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

package net.fabricmc.fabric.impl.menu;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.network.chat.Component;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.menu.v1.FabricMenuProvider;

/**
 * This module's entrypoint, and its install guard.
 *
 * <h2>Why the guard exists, and what would be silent without it</h2>
 *
 * <p>Everything this module publishes can be wrong in a way that has no symptom at startup:
 *
 * <ul>
 *   <li><b>the interface injection.</b> If the class tweaker's
 *       {@code transitive-inject-interface MenuProvider FabricMenuProvider} did not take effect, the
 *       class still loads, still starts, every member comparison still passes — and a mod's
 *       {@code provider instanceof FabricMenuProvider} is simply {@code false}, so its
 *       {@code shouldCloseCurrentScreen()} override is never consulted. That failure is the exact
 *       shape of {@code fabric-item-api-v1}'s measured "an interface mixin discards the
 *       class-tweaker injection" finding.</li>
 *   <li><b>the concrete declaration on the target.</b> If the method
 *       {@code shouldTriggerClientSideContainerClosingOnOpen} were not declared by
 *       {@code MenuProvider} itself, the call site in {@code ServerPlayer.openMenu} would reach
 *       NeoForge's {@code IMenuProviderExtension} default instead of Fabric's bridge — a different
 *       answer for a Fabric mod, and invisible to every member-level check because the member is
 *       present either way. It is also the conflicting-default-method pair this module resolves;
 *       {@code ContractCheck} computes that pair from the deployed jars, and this guard measures on
 *       the loaded classes that it was actually resolved rather than merely declared in a jar.</li>
 * </ul>
 *
 * <p>Both checks are made against the <b>loaded</b> classes, after the class-tweaker translation
 * and after Mixin has run, which is the only moment at which either answer is the one a mod will
 * observe.
 */
public final class NativeBootstrap implements ModInitializer {
	private static volatile boolean installed;

	private static volatile String codecTableLine = "(onInitialize has not run)";

	private static volatile String clientReceiverLine = "(the client entrypoint has not run)";

	/** How many times the moveable injector has run, and what it saw. Diagnostic, read by the drive. */
	private static volatile String injectorDiary = "(ServerPlayerMixin's injector has not run)";

	public static void recordInjectorHit(String detail) {
		injectorDiary = detail;
	}

	public static String injectorDiary() {
		return injectorDiary;
	}

	private NativeBootstrap() {
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Idempotent, and prints once per installation. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println("[Forbric] fabric-menu-api-v1 native: installing; classLoader="
				+ loaderName(NativeBootstrap.class.getClassLoader()));

		verifyBridgesArmed();
		MenuDivergences.reportDeclared();
		Runtime.getRuntime().addShutdownHook(new Thread(MenuDivergences::printOnShutdown,
				"forbric-menu-api-v1-divergence-ledger"));

		System.out.println("[Forbric] fabric-menu-api-v1 native: bridge guard PASSED - MenuProvider is"
				+ " measured to implement FabricMenuProvider, and"
				+ " MenuProvider.shouldTriggerClientSideContainerClosingOnOpen is measured to be declared by"
				+ " MenuProvider itself rather than inherited from NeoForge's IMenuProviderExtension, on the"
				+ " loaded classes before this line was printed");
		System.out.println("[Forbric] fabric-menu-api-v1 native: installed");
	}

	/**
	 * The guard: both rules, against the loaded classes.
	 *
	 * <p>A failure throws {@code IllegalStateException} whose message starts with
	 * {@code FORBRIC-MENU-BRIDGE-NOT-ARMED}, out of this module's {@code main} entrypoint, which
	 * Forbric reports as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}. {@code
	 * probe/run-native-fabric-e2e.ps1} fails on that line and on the absence of the {@code PASSED}
	 * line above.
	 */
	public static void verifyBridgesArmed() {
		if (!FabricMenuProvider.class.isAssignableFrom(MenuProvider.class)) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: "
					+ "net.minecraft.world.MenuProvider does not implement"
					+ " net.fabricmc.fabric.api.menu.v1.FabricMenuProvider, so the class tweaker's"
					+ " transitive-inject-interface directive did not take effect on the loaded interface."
					+ " A mod's 'provider instanceof FabricMenuProvider' would be false and its"
					+ " shouldCloseCurrentScreen() override would never be consulted."
					+ " [target loader=" + loaderName(MenuProvider.class.getClassLoader())
					+ " interfaces=" + java.util.Arrays.toString(MenuProvider.class.getInterfaces())
					+ " interface loader=" + loaderName(FabricMenuProvider.class.getClassLoader()) + "]");
		}

		Method method;

		try {
			method = MenuProvider.class.getMethod("shouldTriggerClientSideContainerClosingOnOpen");
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: "
					+ "net.minecraft.world.MenuProvider.shouldTriggerClientSideContainerClosingOnOpen() is"
					+ " absent from the loaded interface, so the host method this module bridges does not"
					+ " exist at all", e);
		}

		if (method.getDeclaringClass() != MenuProvider.class) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: "
					+ "MenuProvider.shouldTriggerClientSideContainerClosingOnOpen resolves to "
					+ method.getDeclaringClass().getName() + " instead of being declared by"
					+ " net.minecraft.world.MenuProvider, so MenuProviderMixin's concrete declaration — the"
					+ " one that resolves this module's conflicting default methods between FabricMenuProvider"
					+ " and NeoForge's IMenuProviderExtension, and the one that forwards the host's question to"
					+ " Fabric's shouldCloseCurrentScreen() — did not take effect. A Fabric provider's answer"
					+ " would be silently replaced by the host's own default.");
		}

		// The measurement that matters, and the only one that can see a resolution failure: a class
		// that implements MenuProvider without implementing the method has exactly one maximally
		// specific declaration available to it, so if the loaded interface really carries the
		// concrete bridge the call succeeds. Two unrelated defaults for the same erasure throw
		// IncompatibleClassChangeError at the first invokeinterface - which is what a mod's own
		// extended provider would hit somewhere unrelated, with no line of this module in the trace.
		MenuProvider plain = new MenuProvider() {
			@Override
			public Component getDisplayName() {
				return Component.literal("forbric-menu-bridge-guard");
			}

			@Override
			public AbstractContainerMenu createMenu(int id, Inventory inventory, Player player) {
				return null;
			}
		};

		boolean answer;

		try {
			answer = plain.shouldTriggerClientSideContainerClosingOnOpen();
		} catch (IncompatibleClassChangeError conflict) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: "
					+ "calling shouldTriggerClientSideContainerClosingOnOpen() on a plain MenuProvider threw"
					+ " IncompatibleClassChangeError, which means the interface still inherits two unrelated"
					+ " maximally-specific defaults for that erasure (FabricMenuProvider's and NeoForge's"
					+ " IMenuProviderExtension's). MenuProviderMixin's concrete declaration did not resolve"
					+ " them, and every mod call to this method would fail the same way.", conflict);
		}

		if (!answer) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: "
					+ "a plain MenuProvider answered shouldTriggerClientSideContainerClosingOnOpen()=" + answer
					+ ", but the documented default is true in both FabricMenuProvider.shouldCloseCurrentScreen()"
					+ " and NeoForge's IMenuProviderExtension; the bridge is not forwarding the host's question"
					+ " to Fabric's method.");
		}

		// And the direction that matters: a provider that overrides Fabric's method must be able to
		// answer false, which is the whole reason a mod implements it.
		//
		// The cast goes through Object and the class is NAMED rather than anonymous, and both are
		// consequences of the same measured fact: the class tweaker directive is
		// `transitive-inject-interface`, so it adds FabricMenuProvider to every implementor of
		// MenuProvider and does NOT add MenuProvider to a class that implements only
		// FabricMenuProvider. This module's first guard wrote a bare `new FabricMenuProvider() {...}`
		// and cast it, and the launch failed with ClassCastException. A mod's provider is a
		// MenuProvider first and a FabricMenuProvider second, so that is what the guard builds.
		MenuProvider declines = (MenuProvider) (Object) new GuardDecliningProvider();
		boolean declined = declines.shouldTriggerClientSideContainerClosingOnOpen();

		if (declined) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: "
					+ "a MenuProvider whose shouldCloseCurrentScreen() returns false still answered"
					+ " shouldTriggerClientSideContainerClosingOnOpen()=true, so the host's call site is not"
					+ " reaching Fabric's method: Fabric's one behavioural contribution to this host hook is"
					+ " silently ignored.");
		}

		if (!(declines instanceof FabricMenuProvider)) {
			throw new IllegalStateException("FORBRIC-MENU-BRIDGE-NOT-ARMED: a MenuProvider that implements"
					+ " FabricMenuProvider is not an instance of FabricMenuProvider, which cannot happen for a"
					+ " normal class and means the injection was applied to something other than the interface a"
					+ " mod's cast names");
		}
	}

	/**
	 * Called by {@link Networking#onInitialize} once the codec table has been filled.
	 *
	 * <p>Not a guard: a server with no extended menu types legitimately has an empty table. It is
	 * recorded and printed so that "the table was populated" is a cited fact in the run's evidence
	 * rather than something a reader has to infer from the acceptance mod's success.
	 */
	public static void reportCodecTable(int menuTypeCount, int populatedCodecCount) {
		codecTableLine = "[Forbric] fabric-menu-api-v1 native: codec table populated: "
				+ populatedCodecCount + " extended menu type(s) out of " + menuTypeCount
				+ " registered menu type(s) are in Networking.CODEC_BY_ID";
		System.out.println(codecTableLine);
	}

	/** Called by the client entrypoint after the receiver is installed. */
	public static void reportClientReceiver() {
		clientReceiverLine = "[Forbric] fabric-menu-api-v1 native: client receiver installed for"
				+ " " + Networking.OPEN_ID + " (Networking.OpenScreenPayload.ID)";
		System.out.println(clientReceiverLine);
	}

	/** The last codec-table line, or a marker saying the entrypoint has not run. */
	public static String codecTableLine() {
		return codecTableLine;
	}

	/** The last client-receiver line, or a marker saying the client entrypoint has not run. */
	public static String clientReceiverLine() {
		return clientReceiverLine;
	}

	/** Every method this module had to make concrete, for a reader who wants the list. */
	public static List<String> bridgedMembers() {
		List<String> members = new ArrayList<>();
		members.add("net.minecraft.world.MenuProvider implements"
				+ " net.fabricmc.fabric.api.menu.v1.FabricMenuProvider");
		members.add("net.minecraft.world.MenuProvider.shouldTriggerClientSideContainerClosingOnOpen()Z"
				+ " -> FabricMenuProvider.shouldCloseCurrentScreen()Z");
		return members;
	}

	private static String loaderName(ClassLoader loader) {
		return loader == null ? "<bootstrap>" : loader.getClass().getSimpleName() + "@"
				+ Integer.toHexString(System.identityHashCode(loader));
	}

	/**
	 * The guard's declining provider: a {@code MenuProvider} that is also a
	 * {@code FabricMenuProvider} and answers {@code false}.
	 *
	 * <p>A named class, because an anonymous class cannot declare a method that overrides nothing —
	 * and {@code shouldCloseCurrentScreen()} overrides nothing <b>as javac sees the world</b>: it
	 * arrives on {@code MenuProvider} through the class tweaker, which no compile ever observes. That
	 * is exactly why the module's own API declares it and why a mod overrides it.
	 */
	static final class GuardDecliningProvider implements MenuProvider, FabricMenuProvider {
		@Override
		public boolean shouldCloseCurrentScreen() {
			return false;
		}

		@Override
		public Component getDisplayName() {
			return Component.literal("forbric-menu-bridge-guard-declines");
		}

		@Override
		public AbstractContainerMenu createMenu(int id, Inventory inventory, Player player) {
			return null;
		}
	}
}
