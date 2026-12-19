package net.fabricmc.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares that a class implements an interface only in the specified environment.
 *
 * <p><b>Forbric note:</b> retained for link compatibility only; Forbric performs no
 * interface stripping. See {@link Environment}.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.EnvironmentInterface}.
 */
@Retention(RetentionPolicy.CLASS)
@Repeatable(EnvironmentInterfaces.class)
@Target(ElementType.TYPE)
@Documented
public @interface EnvironmentInterface {
	/**
	 * The environment type the interface is only implemented in.
	 */
	EnvType value();

	/**
	 * The interface class.
	 */
	Class<?> itf();
}
