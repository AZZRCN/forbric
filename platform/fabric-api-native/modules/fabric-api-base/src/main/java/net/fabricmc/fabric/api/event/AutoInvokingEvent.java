package net.fabricmc.fabric.api.event;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Indicates that this {@link Event} is auto-invoking: it calls the event callback implemented
 * by a context parameter type automatically and without registration.
 *
 * <p>This means that this event can be listened to in two ways:
 * <ul>
 *     <li>If the consumer is the context parameter and it implements the callback, it will be
 *     automatically invoked, don't register manually.</li>
 *     <li>Otherwise, there is no invocation and the listener needs manual registration as
 *     usual.</li>
 * </ul>
 *
 * <p>There may be more than one context parameter.
 *
 * <p><b>Retention and target are part of the contract.</b> Upstream declares
 * {@code RUNTIME} retention over {@code FIELD} and {@code METHOD}, and it matters: the
 * annotation is read reflectively by the code that decides whether to auto-invoke. A
 * {@code CLASS}-retention copy would compile and link and then never auto-invoke anything.
 *
 * <p><b>This is a documentation-only annotation.</b> The event factory has to implement the
 * functionality explicitly by checking the parameter type and invoking it. Annotating a field
 * with it changes nothing by itself.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.FIELD, ElementType.METHOD })
public @interface AutoInvokingEvent {
}
