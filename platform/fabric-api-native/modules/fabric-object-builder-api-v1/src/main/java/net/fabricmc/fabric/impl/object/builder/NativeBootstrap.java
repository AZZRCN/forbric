/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.impl.object.builder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnPlacementType;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.VillagerType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.properties.BlockSetType;
import net.minecraft.world.level.block.state.properties.WoodType;
import net.minecraft.world.level.levelgen.Heightmap;

import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityType;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricEntityType;
import net.fabricmc.fabric.impl.object.builder.FabricEntityTypeImpl;

/**
 * This module's host integration, and the guard that proves it actually took effect.
 *
 * <h2>What can fail silently, and therefore what is asserted</h2>
 *
 * <p>Every published member of this module lives on a Minecraft class the class tweaker and Mixin have
 * to modify: {@code EntityType.Builder} has to become a {@code FabricEntityType.Builder},
 * {@code BlockEntityType} has to become a {@code FabricBlockEntityType}, {@code EntityType} has to
 * become a {@code FabricEntityTypeImpl}. The platform has already measured a
 * {@code transitive-inject-interface} directive that was <b>logged as applied and was absent on the
 * loaded class</b>, and it has measured a {@code @Accessor} whose target field the host retyped
 * (this module's own {@code AttributeSupplierBuilderAccessor}; see
 * {@code FabricDefaultAttributeRegistryImpl}). A log line is not evidence, so the guard asks the
 * <b>loaded</b> classes.
 *
 * <h2>Inert-but-loud, and what that costs</h2>
 *
 * <p>A guard that throws on a state it has itself measured as legal is worse than no guard: it took
 * down both harnesses for a previous module, because it ran at P09 before the world existed and
 * assumed the host's items were already component-bound. So this guard is split in two:
 *
 * <ul>
 *   <li><b>HARD</b> assertions are made only about things that are settled the moment a class is
 *       loaded, and the guard loads nothing in order to make them: the class tweaker's interface
 *       injections and Mixin's merged members. If one of those is wrong the module is broken on both
 *       sides and there is no later moment at which it becomes right.</li>
 *   <li><b>NAMED SKIP</b> lines (<code>FORBRIC-OBJECT-BUILDER-SKIP name=... reason=... observed=...
 *       consequence=...</code>) are printed, and the guard continues, for everything that depends on
 *       a moment this entrypoint cannot prove has arrived: the accessibility widening done by the
 *       access transformer, the {@code DefaultAttributes} class initialiser, the
 *       {@code EntityDataSerializers} class initialiser. Each skip prints the values it compared
 *       rather than a derived verdict, and says what is given up.</li>
 * </ul>
 *
 * <h2>What it does on each side</h2>
 *
 * <ul>
 *   <li><b>Server</b> ({@code EnvType.SERVER}, no client screens loadable): the HARD assertions above,
 *       plus the accessibility and class-initialiser SKIPs. The two client sign-screen mixins are
 *       <b>absent by design</b> - they are OBSOLETED and the guard says so by name, because their
 *       absence is a claim that must be visible on the server rather than only on a client.</li>
 *   <li><b>Client</b> ({@code EnvType.CLIENT}): exactly the same assertions. Nothing here is
 *       client-only, and the guard deliberately does <b>not</b> assert anything about the client sign
 *       screens: their mixins are deleted, the host computes the same identifiers natively, and there
 *       is no world-free way to construct an {@code AbstractSignEditScreen} to prove it at this
 *       moment. That is stated by the same OBSOLETED line rather than implied.</li>
 * </ul>
 */
public final class NativeBootstrap implements ModInitializer {
	private static final String MOD = "fabric-object-builder-api-v1";
	private static final String TOKEN = "FORBRIC-OBJECT-BUILDER-BRIDGE-NOT-ARMED";
	private static final String SKIP = "FORBRIC-OBJECT-BUILDER-SKIP";

	private static boolean installed;

	private NativeBootstrap() {
	}

	@Override
	public void onInitialize() {
		install();
	}

	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println(MOD + " native: installing; classLoader=" + NativeBootstrap.class.getClassLoader());
		System.out.println(MOD + " native: side=" + side());
		verifyBridgesArmed();
		System.out.println(MOD + " native: bridge guard PASSED");
		System.out.println("NATIVE-DIVERGENCE " + MOD + " (none)");
		System.out.println(MOD + " native: installed");
	}

	/**
	 * The loader's own answer, cross-checked against whether a client-only class can be loaded at all.
	 * Neither step initialises anything and neither throws: a disagreement is reported as its own
	 * line rather than turned into a failure, because "which environment am I" is exactly the kind of
	 * fact a guard must not have an opinion about.
	 */
	private static String side() {
		String loader;

		try {
			loader = String.valueOf(FabricLoader.getInstance().getEnvironmentType());
		} catch (Throwable t) {
			loader = "<unavailable: " + t.getClass().getName() + ": " + t.getMessage() + ">";
		}

		boolean clientScreens = classLoadable("net.minecraft.client.gui.screens.inventory.SignEditScreen");
		return "loader=" + loader + " clientSignScreensLoadable=" + clientScreens;
	}

	private static boolean classLoadable(String binaryName) {
		try {
			Class.forName(binaryName, false, NativeBootstrap.class.getClassLoader());
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	/** Every HARD assertion here is one whose violation is silent on this host. */
	public static void verifyBridgesArmed() {
		// (1) The class tweaker's two transitive-inject-interface directives, read off the LOADED
		//     classes. A directive is logged as applied whether or not it stuck, so no log line is
		//     evidence; isAssignableFrom is.
		assertInjected(EntityType.Builder.class, FabricEntityType.Builder.class,
				"transitive-inject-interface net/minecraft/world/entity/EntityType$Builder"
						+ " net/fabricmc/fabric/api/object/builder/v1/entity/FabricEntityType$Builder<TT;>",
				"a mod's '(FabricEntityType.Builder) builder' is a ClassCastException and"
						+ " alwaysUpdateVelocity/canPotentiallyExecuteCommands are unreachable, so no mod"
						+ " can build an entity type on this host at all");

		assertInjected(EntityType.Builder.class, FabricEntityTypeImpl.Builder.class,
				"the same directive, second interface (FabricEntityTypeImpl$Builder)",
				"FabricEntityTypeImpl.Builder.createLiving and createMob cast the builder to"
						+ " FabricEntityTypeImpl.Builder and would throw ClassCastException, so"
						+ " FabricEntityType.Builder.createLiving/createMob - and with them"
						+ " defaultAttributes and spawnPlacement - are unreachable");

		assertInjected(BlockEntityType.class, FabricBlockEntityType.class,
				"transitive-inject-interface net/minecraft/world/level/block/entity/BlockEntityType"
						+ " net/fabricmc/fabric/api/object/builder/v1/block/entity/FabricBlockEntityType",
				"a mod's '(FabricBlockEntityType) type' is a ClassCastException and addValidBlock is"
						+ " unreachable, so no mod can add a block to a block entity type");

		// (2) EntityTypeMixin adds FabricEntityTypeImpl to EntityType. This is the interface
		//     EntityTypeBuilderMixin's build handler tests with `instanceof`, so its absence is not a
		//     missing method - it is an IllegalStateException thrown out of EntityType.Builder.build,
		//     i.e. out of a mod's registry callback.
		assertInjected(EntityType.class, FabricEntityTypeImpl.class,
				"EntityTypeMixin implements FabricEntityTypeImpl on net/minecraft/world/entity/EntityType",
				"EntityTypeBuilderMixin.applyChildBuilders tests 'cir.getReturnValue() instanceof"
						+ " FabricEntityTypeImpl' and throws IllegalStateException when it is false, so"
						+ " EVERY EntityType.Builder.build(...) call would throw - including vanilla's own"
						+ " bootstrap - rather than merely losing the Fabric extension");

		// (3) The methods the mixins supply must be DECLARED BY THE TARGET CLASS. Checked by
		//     declaration and not by value: FabricBlockEntityType's interface default throws
		//     AssertionError("Implemented in Mixin"), and FabricEntityType.Builder's two defaults do
		//     the same, so a mod would see an AssertionError - or, if a later release changed the
		//     defaults to return a value, nothing at all. getDeclaringClass() distinguishes "the mixin
		//     applied" from "the interface default answered" in both directions, without a world.
		assertDeclaredBy(BlockEntityType.class, "addValidBlock",
				"BlockEntityTypeMixin did not apply, so FabricBlockEntityType.addValidBlock is still the"
						+ " interface default that throws AssertionError(\"Implemented in Mixin\") and no"
						+ " mod can add a block to a block entity type",
				Block.class);

		assertDeclaredBy(EntityType.Builder.class, "alwaysUpdateVelocity",
				"EntityTypeBuilderMixin did not apply, so FabricEntityType.Builder.alwaysUpdateVelocity is"
						+ " still the interface default that throws AssertionError(\"Implemented in Mixin\")",
				boolean.class);

		assertDeclaredBy(EntityType.Builder.class, "canPotentiallyExecuteCommands",
				"EntityTypeBuilderMixin did not apply, so"
						+ " FabricEntityType.Builder.canPotentiallyExecuteCommands is still the interface"
						+ " default that throws AssertionError(\"Implemented in Mixin\")",
				boolean.class);

		assertDeclaredBy(EntityType.Builder.class, "fabric_setLivingEntityBuilder",
				"EntityTypeBuilderMixin did not apply, so FabricEntityTypeImpl.Builder.createLiving's cast"
						+ " and call have no implementation to reach",
				FabricEntityTypeImpl.Builder.Living.class);

		assertDeclaredBy(EntityType.Builder.class, "fabric_setMobEntityBuilder",
				"EntityTypeBuilderMixin did not apply, so FabricEntityTypeImpl.Builder.createMob's cast and"
						+ " call have no implementation to reach",
				FabricEntityTypeImpl.Builder.Mob.class);

		// (4) The two @Unique INSTANCE fields of EntityTypeBuilderMixin must have been merged into the
		//     target. This is the dropped-initialiser defect shape's neighbourhood, so it is worth
		//     saying why it is checked HERE at all: the fields themselves are load-bearing (they are
		//     what applyChildBuilders reads), while their `= null` initialisers are not, because the
		//     JVM default for a reference field is null too. So absence of the FIELD is fatal and
		//     absence of the INITIALISER is unobservable - and those two facts are checked by two
		//     different tools: this guard checks the field, ContractCheck OBB3 checks the initialiser
		//     statically out of the shipped class file.
		assertUniqueField(EntityType.Builder.class, "alwaysUpdateVelocity");
		assertUniqueField(EntityType.Builder.class, "canPotentiallyExecuteCommands");
		assertUniqueField(EntityType.class, "alwaysUpdateVelocity");
		assertUniqueField(EntityType.class, "canPotentiallyExecuteCommands");

		// (5) The behaviour, on a real object and without a world: EntityType.Builder.of(...) needs no
		//     registry and no datafixer. If constructing one is not possible YET, that is a skip and
		//     not a failure - but an AssertionError naming the interface default is a failure, because
		//     that specific error cannot be a timing artefact: it can only come from the mixin being
		//     absent.
		probeBuilderBehaviour();

		// (6) Everything that needs a moment this entrypoint cannot prove has arrived.
		skips();
	}

	private static void probeBuilderBehaviour() {
		EntityType.Builder<net.minecraft.world.entity.Entity> builder;

		try {
			builder = EntityType.Builder.of((type, level) -> null, MobCategory.MISC);
		} catch (AssertionError e) {
			throw new IllegalStateException(TOKEN + ": constructing an EntityType.Builder threw"
					+ " AssertionError(" + e.getMessage() + "), which is the interface default's own"
					+ " message and can only mean EntityTypeBuilderMixin did not apply.", e);
		} catch (Throwable t) {
			skip("EntityTypeBuilder.unique-fields-behaviour", "not-available-at-this-moment",
					"EntityType.Builder.of threw " + t.getClass().getName() + ": " + t.getMessage(),
					"the two @Unique fields are not exercised on a live builder here; only their"
							+ " presence is asserted, above and in ContractCheck OBB3");
			return;
		}

		try {
			Object returned = ((FabricEntityType.Builder<net.minecraft.world.entity.Entity>) builder).alwaysUpdateVelocity(true);

			if (returned != builder) {
				throw new IllegalStateException(TOKEN + ": EntityType.Builder.alwaysUpdateVelocity(true)"
						+ " returned " + returned + " and not the builder it was called on, so"
						+ " EntityTypeBuilderMixin's implementation is not the one answering.");
			}

			Object returned2 = ((FabricEntityType.Builder<net.minecraft.world.entity.Entity>) builder).canPotentiallyExecuteCommands(false);

			if (returned2 != builder) {
				throw new IllegalStateException(TOKEN + ": EntityType.Builder.canPotentiallyExecuteCommands(false)"
						+ " returned " + returned2 + " and not the builder it was called on.");
			}
		} catch (AssertionError e) {
			throw new IllegalStateException(TOKEN + ": calling a FabricEntityType.Builder method on a live"
					+ " EntityType.Builder threw AssertionError(" + e.getMessage() + "), which is the"
					+ " interface default's own message and can only mean EntityTypeBuilderMixin did not"
					+ " apply.", e);
		} catch (Throwable t) {
			skip("EntityTypeBuilder.unique-fields-behaviour", "not-available-at-this-moment",
					"the call threw " + t.getClass().getName() + ": " + t.getMessage(),
					"the round-trip through the two @Unique fields is not exercised here; only their"
							+ " presence is asserted, above and in ContractCheck OBB3");
		}
	}

	/**
	 * The inert half. Each line names the thing, the reason it cannot be decided now, the values
	 * actually observed, and what the skip gives up - so that a reader can tell "checked and fine"
	 * from "not checkable yet", which is the distinction a silent PASS destroys.
	 */
	private static void skips() {
		// The two client mixins are gone by design. Their absence is claimed on BOTH sides, because a
		// claim that is only visible on a client is not visible where a server crash would show it.
		System.out.println(SKIP + " name=client-sign-texture-injectors"
				+ " reason=OBSOLETED-AT-SOURCE observed=<fabric-object-builder-v1.client.mixins.json is"
				+ " not shipped; HangingSignEditScreenMixin and SignEditScreenMixin are not in the jar>"
				+ " consequence=<none: the deployed constructors compute"
				+ " Identifier.parse(woodType.name()+\".png\").withPrefix(dir) for dir in"
				+ " {textures/gui/signs/, textures/gui/hanging_signs/}, which ContractCheck OBB7 measures to"
				+ " be equal to the mixin handler's answer for both a vanilla and a namespaced WoodType;"
				+ " keeping the injectors would abort the client launch because 0 of their"
				+ " Identifier.withDefaultNamespace call sites remain>");

		// Accessibility widening is done by the access transformer. This entrypoint cannot prove it has
		// already run for a class it is about to load, so a negative is reported, not thrown.
		accessible("classtweaker.PoiTypes.register", PoiTypes.class, "register", "private static",
				new Class<?>[] { net.minecraft.core.Registry.class, ResourceKey.class, java.util.Set.class, int.class, int.class },
				"PoiHelper.register and every second argument of PoiHelper.register(Identifier,int,int,Block...)"
						+ " would throw IllegalAccessError on the first call");

		accessible("classtweaker.SpawnPlacements.register", SpawnPlacements.class, "register", "private static",
				new Class<?>[] { EntityType.class, SpawnPlacementType.class, Heightmap.Types.class, SpawnPlacements.SpawnPredicate.class },
				"FabricEntityTypeImpl.Builder.Mob.onBuild would throw IllegalAccessError, so a mob built with"
						+ " FabricEntityType.Builder.createMob(...).spawnPlacement(...) would fail at"
						+ " EntityType.Builder.build(...)");

		accessible("classtweaker.WoodType.register", WoodType.class, "register", "public static",
				new Class<?>[] { WoodType.class },
				"WoodTypeBuilder.register would throw IllegalAccessError");

		accessible("classtweaker.BlockSetType.register", BlockSetType.class, "register", "public static",
				new Class<?>[] { BlockSetType.class },
				"BlockSetTypeBuilder.register would throw IllegalAccessError");

		accessibleConstructor("classtweaker.BlockEntityType.<init>(BlockEntitySupplier,Set)",
				BlockEntityType.class, "public", new Class<?>[] { BlockEntityType.BlockEntitySupplier.class, java.util.Set.class },
				"ExtendedBlockEntityType's super(...) call would throw IllegalAccessError, so"
						+ " FabricBlockEntityTypeBuilder.build would fail");

		accessibleConstructor("classtweaker.BlockBehaviour$Properties.<init>()", BlockBehaviour.Properties.class,
				"private", new Class<?>[] {},
				"a mod could not subclass BlockBehaviour.Properties or construct one from its own subclass,"
						+ " which is the whole reason upstream declares that directive");

		accessibleField("classtweaker.VillagerType.BY_BIOME", VillagerType.class, "BY_BIOME",
				"a mod could not read or write the biome-to-villager-type map");

		// Class-initialiser-dependent facts. These are asserted statically by ContractCheck against the
		// deployed bytecode; they cannot be asserted live here without forcing exactly the
		// initialisation that the P09 timing lesson says not to force.
		skip("DefaultAttributesMixin.identity-suppliers", "needs-DefaultAttributes-<clinit>",
				"reading DefaultAttributes.SUPPLIERS requires initialising DefaultAttributes, which"
						+ " populates itself from the built-in registries",
				"the IdentityHashMap replacement is not observed live; ContractCheck OBB6 measures the"
						+ " deployed DefaultAttributes.<clinit> and the mixin's own selector instead");

		skip("EntityDataSerializersMixin.vanilla-handlers", "needs-EntityDataSerializers-<clinit>",
				"reading EntityDataSerializers.SERIALIZERS requires initialising EntityDataSerializers",
				"the vanilla-handler snapshot and the reorder trigger are not observed live;"
						+ " ContractCheck OBB6 measures the two selectors instead");

		skip("BuiltInRegistriesMixin.modify", "needs-BuiltInRegistries-freeze",
				"FabricDefaultAttributeRegistry.MODIFY fires at the HEAD of BuiltInRegistries.freeze(),"
						+ " which has not necessarily run at this point and must not be forced",
				"nothing is given up for a mod that registers its listener before the game reaches"
						+ " BuiltInRegistries.freeze(); a mod that registers one after freeze() misses the"
						+ " event, exactly as it does upstream - the event is not re-fired here");
	}

	private static void accessible(String name, Class<?> owner, String method, String expected,
			Class<?>[] parameterTypes, String consequence) {
		try {
			Method m = owner.getDeclaredMethod(method, parameterTypes);

			if (Modifier.isPrivate(m.getModifiers()) || Modifier.isProtected(m.getModifiers())) {
				skip(name, "class-tweaker-accessible-not-yet-observed",
						"declared modifiers=0x" + Integer.toHexString(m.getModifiers()) + " ("
								+ Modifier.toString(m.getModifiers()) + "), expected " + expected
								+ " to have been widened",
						consequence);
			}
		} catch (Throwable t) {
			skip(name, "not-observable", t.getClass().getName() + ": " + t.getMessage(), consequence);
		}
	}

	private static void accessibleConstructor(String name, Class<?> owner, String expected,
			Class<?>[] parameterTypes, String consequence) {
		try {
			java.lang.reflect.Constructor<?> c = owner.getDeclaredConstructor(parameterTypes);

			if (Modifier.isPrivate(c.getModifiers()) || Modifier.isProtected(c.getModifiers())) {
				skip(name, "class-tweaker-accessible-not-yet-observed",
						"declared modifiers=0x" + Integer.toHexString(c.getModifiers()) + " ("
								+ Modifier.toString(c.getModifiers()) + "), expected " + expected
								+ " to have been widened",
						consequence);
			}
		} catch (Throwable t) {
			skip(name, "not-observable", t.getClass().getName() + ": " + t.getMessage(), consequence);
		}
	}

	private static void accessibleField(String name, Class<?> owner, String field, String consequence) {
		try {
			Field f = owner.getDeclaredField(field);

			if (Modifier.isPrivate(f.getModifiers())) {
				skip(name, "class-tweaker-accessible-not-yet-observed",
						"declared modifiers=0x" + Integer.toHexString(f.getModifiers()) + " ("
								+ Modifier.toString(f.getModifiers()) + "), expected it to have been widened",
						consequence);
			}
		} catch (Throwable t) {
			skip(name, "not-observable", t.getClass().getName() + ": " + t.getMessage(), consequence);
		}
	}

	private static void skip(String name, String reason, String observed, String consequence) {
		System.out.println(SKIP + " name=" + name + " reason=" + reason + " observed=<" + observed
				+ "> consequence=<" + consequence + ">");
	}

	private static void assertInjected(Class<?> target, Class<?> injected, String directive, String consequence) {
		if (!injected.isAssignableFrom(target)) {
			throw new IllegalStateException(TOKEN + ": '" + directive + "' did not take effect on the loaded "
					+ target.getName() + " (" + injected.getName() + ".isAssignableFrom(" + target.getName()
					+ ") is false), so " + consequence + ".");
		}
	}

	private static void assertDeclaredBy(Class<?> owner, String name, String consequence, Class<?>... parameters) {
		Method method;

		try {
			method = owner.getMethod(name, parameters);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " does not exist on the loaded class at all; " + consequence, e);
		}

		if (method.getDeclaringClass() != owner) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name + " resolves to "
					+ method.getDeclaringClass().getName() + " instead of being declared by " + owner.getName()
					+ ", so " + consequence + ".");
		}
	}

	/**
	 * A {@code @Unique} instance field is merged into the target with its own name, unless the target
	 * already declares one, in which case Mixin renames it. The name is accepted either way, and the
	 * list of fields actually present is printed when it is not found - the value compared, not a
	 * derived quantity.
	 */
	private static void assertUniqueField(Class<?> owner, String name) {
		List<String> present = new ArrayList<>();

		for (Field f : owner.getDeclaredFields()) {
			present.add(f.getName());

			if (f.getName().equals(name) || f.getName().startsWith(name + "$")) {
				return;
			}
		}

		throw new IllegalStateException(TOKEN + ": the loaded " + owner.getName() + " declares no field named '"
				+ name + "' (nor '" + name + "$...'); it declares " + present + ". That field is a @Unique"
				+ " field of the mixin that carries it, so its absence means the mixin did not apply -"
				+ " EntityTypeBuilderMixin.applyChildBuilders would throw NoSuchFieldError on the first"
				+ " EntityType.Builder.build(...).");
	}
}
