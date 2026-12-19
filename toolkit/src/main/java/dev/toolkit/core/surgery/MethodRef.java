package dev.toolkit.core.surgery;

import org.objectweb.asm.Opcodes;

/**
 * One method discovered in the game's classes for the picker: the exact
 * owner/name/descriptor plus its access flags.
 *
 * <p>The picker never invents a descriptor: a row is only created from a real
 * class file. That is why choosing a method by browsing cannot produce a target
 * that does not exist.
 */
public record MethodRef(String owner, String name, String descriptor, int access) {

    public boolean isAbstract() {
        return (this.access & Opcodes.ACC_ABSTRACT) != 0;
    }

    public boolean isNative() {
        return (this.access & Opcodes.ACC_NATIVE) != 0;
    }

    public boolean isSynthetic() {
        return (this.access & Opcodes.ACC_SYNTHETIC) != 0
                || (this.access & Opcodes.ACC_BRIDGE) != 0;
    }

    public boolean patchable() {
        return !isAbstract() && !isNative() && !isSynthetic();
    }

    public String key() {
        return this.owner + "#" + this.name + this.descriptor;
    }

    public String simpleOwner() {
        int dot = this.owner.lastIndexOf('.');
        return dot < 0 ? this.owner : this.owner.substring(dot + 1);
    }

    /** A row label that always shows the descriptor, so two overloads are distinct. */
    public String display() {
        StringBuilder out = new StringBuilder(this.owner).append('#').append(this.name)
                .append(this.descriptor);
        if (isAbstract()) {
            out.append(" [abstract]");
        }
        if (isNative()) {
            out.append(" [native]");
        }
        if (isSynthetic()) {
            out.append(" [synthetic]");
        }
        return out.toString();
    }

    public SurgeryTarget target() {
        return new SurgeryTarget(this.owner, this.name, this.descriptor);
    }
}
