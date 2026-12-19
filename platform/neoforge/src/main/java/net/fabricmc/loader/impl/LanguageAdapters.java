package net.fabricmc.loader.impl;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.LanguageAdapterException;

/**
 * The {@code default} language adapter: turns a {@code fabric.mod.json} entrypoint notation into
 * an object.
 *
 * <p>Fabric's default notation has three forms, all supported here because they all occur in
 * real mods:
 *
 * <ol>
 *   <li>{@code package.MyClass} - a no-arg constructor is invoked;</li>
 *   <li>{@code package.MyClass::member} - a static field's value is read, or the named method is
 *       bound as an implementation of the entrypoint interface. This is the "value object" form:
 *       a singleton such as a Kotlin {@code object} is declared as {@code Class::INSTANCE}.</li>
 * </ol>
 *
 * <p>This class mirrors Fabric Loader 0.20.1's
 * {@code net.fabricmc.loader.impl.util.DefaultLanguageAdapter}, whose bytecode was read rather
 * than guessed (see {@code probe/evidence/ENTRYPOINT-VALUE-OBJECT-2026-12-06.md}): the notation is
 * split on {@code "::"} BEFORE any class name is used, more than one separator is invalid, a
 * declared field wins over a method of the same name and must be static and assignable to the
 * requested type, and the method form is bound with {@link MethodHandleProxies} (a proxy), not
 * invoked eagerly. The method form only exists for interface types, which entrypoint types are.
 *
 * <p>The {@code type} argument is enforced here: the class form with {@code isAssignableFrom}, the
 * field form with the field's declared type, and the method form by the proxy itself. A mod whose
 * {@code main} entrypoint does not implement {@code ModInitializer} therefore fails loudly at
 * resolution instead of with a confusing {@code ClassCastException} later.
 */
public final class LanguageAdapters {

	/** One {@code "::"} is a value object; two separators is not a notation Fabric accepts. */
	private static final String SEPARATOR = "::";

	private LanguageAdapters() {
	}

	/**
	 * Creates an object of {@code type} from an arbitrary string declaration.
	 *
	 * @param mod  the declaring mod; only used to name the provider in an error, may be null
	 * @param value the string declaration of the object
	 * @param type the type the created object must be an instance of
	 * @throws LanguageAdapterException if the notation is invalid, the class is missing, the member
	 *                                  does not exist or is not accessible, or the result is not an
	 *                                  instance of {@code type}
	 */
	public static <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
		if (value == null || value.isEmpty()) {
			throw new LanguageAdapterException("Empty entrypoint declaration for " + type.getName());
		}

		/*
		 * Fabric 0.20.1 uses String.split("::") with no limit; that drops trailing empty strings, so
		 * "a.b.C::" is the class form there and is kept identical here.
		 */
		String[] parts = value.split(SEPARATOR);
		if (parts.length >= 3) {
			throw new LanguageAdapterException("Invalid handle format: " + value);
		}

		String className = parts[0].trim();
		if (className.isEmpty()) {
			throw new LanguageAdapterException("Entrypoint declaration '" + value + "' has an empty class name");
		}

		Class<?> candidate = loadClass(mod, className);

		if (parts.length == 1) {
			if (!type.isAssignableFrom(candidate)) {
				throw new LanguageAdapterException("Class " + candidate.getName() + " cannot be cast to "
						+ type.getName() + "!");
			}
			return type.cast(instantiate(candidate, value));
		}

		return type.cast(resolveMember(candidate, parts[1], value, type));
	}

	private static Class<?> loadClass(ModContainer mod, String className) throws LanguageAdapterException {
		ClassLoader loader = Thread.currentThread().getContextClassLoader();
		if (loader == null) {
			loader = LanguageAdapters.class.getClassLoader();
		}

		try {
			return Class.forName(className, false, loader);
		} catch (ClassNotFoundException e) {
			String declaredBy = mod == null ? "" : " of mod '" + mod.getMetadata().getId() + "'";
			throw new LanguageAdapterException("Entrypoint class '" + className + "'" + declaredBy
					+ " could not be loaded", e);
		}
	}

	private static Object instantiate(Class<?> candidate, String notation) throws LanguageAdapterException {
		try {
			java.lang.reflect.Constructor<?> constructor = candidate.getDeclaredConstructor();

			if (!Modifier.isPublic(constructor.getModifiers())) {
				throw new LanguageAdapterException("Entrypoint class '" + candidate.getName()
						+ "' declared by '" + notation + "' has no public no-argument constructor");
			}

			return constructor.newInstance();
		} catch (NoSuchMethodException e) {
			throw new LanguageAdapterException("Entrypoint class '" + candidate.getName()
					+ "' declared by '" + notation + "' has no no-argument constructor", e);
		} catch (InstantiationException | IllegalAccessException e) {
			throw new LanguageAdapterException("Entrypoint class '" + candidate.getName()
					+ "' declared by '" + notation + "' could not be instantiated", e);
		} catch (InvocationTargetException e) {
			throw new LanguageAdapterException("Entrypoint class '" + candidate.getName()
					+ "' declared by '" + notation + "' threw from its constructor", e.getCause());
		}
	}

	/**
	 * Resolves {@code owner::member}. A declared field wins; otherwise the member must name exactly
	 * one method (or constructor, for {@code ::<init>}) that can stand in for the interface method.
	 */
	private static Object resolveMember(Class<?> candidate, String memberName, String notation, Class<?> type)
			throws LanguageAdapterException {
		List<Executable> candidates = new ArrayList<>();

		for (Method method : candidate.getDeclaredMethods()) {
			if (method.getName().equals(memberName)) {
				candidates.add(method);
			}
		}

		if (memberName.equals("<init>")) {
			candidates.addAll(Arrays.asList(candidate.getDeclaredConstructors()));
		}

		Field field;

		try {
			field = candidate.getDeclaredField(memberName);
		} catch (NoSuchFieldException e) {
			field = null;
		}

		if (field != null) {
			// Fabric's order and its exact refusals. A field and a method of the same name is
			// ambiguous rather than "field wins silently": the author could have meant either.
			if (!Modifier.isStatic(field.getModifiers())) {
				throw new LanguageAdapterException("Field " + notation + " must be static!");
			}
			if (!candidates.isEmpty()) {
				throw new LanguageAdapterException("Ambiguous " + notation + " - refers to both field and method!");
			}
			if (!type.isAssignableFrom(field.getType())) {
				throw new LanguageAdapterException("Field " + notation + " cannot be cast to " + type.getName() + "!");
			}

			try {
				// Deliberately NOT setAccessible: Fabric reads the member as declared, so a private
				// field is reported as inaccessible rather than silently opened up.
				return field.get(null);
			} catch (IllegalAccessException e) {
				throw new LanguageAdapterException("Field " + notation + " cannot be accessed!", e);
			}
		}

		// The method form. Fabric binds the member as the interface implementation; it does not call
		// a factory and use its return value, so a no-arg void method works and a factory does not.
		if (!type.isInterface()) {
			throw new LanguageAdapterException("Cannot proxy method " + notation + " to non-interface type "
					+ type.getName() + "!");
		}
		if (candidates.isEmpty()) {
			throw new LanguageAdapterException("Could not find " + notation + "!");
		}
		if (candidates.size() >= 2) {
			throw new LanguageAdapterException("Found multiple method entries of name " + notation + "!");
		}

		Executable executable = candidates.get(0);
		Object receiver = null;
		MethodHandle handle;

		try {
			if (executable instanceof Method) {
				Method method = (Method) executable;

				if (!Modifier.isStatic(method.getModifiers())) {
					receiver = instantiate(candidate, notation);
				}

				handle = MethodHandles.lookup().unreflect(method);
			} else {
				handle = MethodHandles.lookup().unreflectConstructor((Constructor<?>) executable);
			}
		} catch (IllegalAccessException e) {
			throw new LanguageAdapterException("Method " + notation + " cannot be accessed!", e);
		}

		if (receiver != null) {
			handle = handle.bindTo(receiver);
		}

		try {
			return MethodHandleProxies.asInterfaceInstance(type, handle);
		} catch (RuntimeException e) {
			throw new LanguageAdapterException("Cannot proxy " + notation + " to " + type.getName() + ": "
					+ e.getClass().getSimpleName() + ": " + e.getMessage(), e);
		}
	}
}
