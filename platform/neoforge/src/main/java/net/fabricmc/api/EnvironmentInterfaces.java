package net.fabricmc.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Container for repeated {@link EnvironmentInterface} annotations.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.EnvironmentInterfaces}.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
@Documented
public @interface EnvironmentInterfaces {
	/**
	 * The held {@link EnvironmentInterface} annotations.
	 */
	EnvironmentInterface[] value();
}
