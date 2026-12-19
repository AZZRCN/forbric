package net.fabricmc.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares that the annotated element is present only in the specified environment.
 *
 * <p><b>Forbric note:</b> this annotation is retained here purely so that mods which
 * reference or emit it still link. Forbric does <b>not</b> perform Fabric Loader's
 * environment stripping pass, so an {@code @Environment(EnvType.CLIENT)} member that a
 * dedicated server would have had removed is instead present and may fail to link on
 * the other side. The annotation value is never inspected by this shim.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.Environment}.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.FIELD, ElementType.CONSTRUCTOR, ElementType.PACKAGE})
@Documented
public @interface Environment {
	/**
	 * The environment type the annotated element is only present in.
	 */
	EnvType value();
}
