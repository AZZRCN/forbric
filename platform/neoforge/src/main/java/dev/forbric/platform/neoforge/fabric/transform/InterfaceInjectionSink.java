package dev.forbric.platform.neoforge.fabric.transform;

import java.util.List;

/**
 * Where a class tweaker's {@code inject-interface} directives go.
 *
 * <h2>Why an interface rather than a call</h2>
 *
 * <p>{@link AccessWidenerBridge} is deliberately a dependency-free translator: it links only the JDK
 * and the two other classes next to it, which is what lets the bootstrap compile it from the same
 * source file rather than copying it (see {@code platform/bootstrap/build.gradle}). The thing that
 * <em>applies</em> an interface injection is a {@code ClassProcessor} in
 * {@code dev.forbric.bootstrap}, which links FML's SPI and ASM-tree and therefore cannot be a
 * compile-time dependency here without inverting that.
 *
 * <p>So the translator states the requirement ("these directives must be applied by someone") and
 * the caller supplies the someone. A caller that supplies none gets a refusal naming the directives,
 * which is the correct outcome: silently producing an access transformer that lacks them would let
 * a mod load and then fail on a cast to an interface that was never added.
 */
public interface InterfaceInjectionSink {

    /**
     * Records the injections of one class tweaker.
     *
     * @param origin     jar-relative name of the class tweaker the directives came from
     * @param injections the directives, in declaration order
     */
    void accept(String origin, List<ClassTweakerFile.InjectedInterface> injections);

    /** Names the implementation for the translator's provenance notes. */
    String describe();
}
