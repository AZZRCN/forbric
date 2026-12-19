package dev.forbric.platform.neoforge.fabric.transform;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * A {@link ClassAccessResolver} backed by real class files, using a hand-rolled
 * class-file reader.
 *
 * <p>The skill needed here is small and fixed: the {@code access_flags} word
 * lives immediately after the constant pool, so the reader only has to walk the
 * pool to find it. Doing it by hand avoids adding ASM to a package that is
 * otherwise dependency-free and unit-testable, and keeps the translator usable
 * from a plain {@code javac}/{@code java} harness.
 *
 * <p>Sources are added lazily; a class is read at most once and missing classes
 * report {@link OptionalInt#empty()} rather than throwing, so a widener may
 * legitimately reference classes that live in another jar.
 */
public final class ClassFileAccessReader implements ClassAccessResolver, AutoCloseable {

    private final Map<String, OptionalInt> classCache = new HashMap<>();
    private final Map<String, OptionalInt> memberCache = new HashMap<>();
    private final Map<String, String> recordCanonical = new HashMap<>();
    private final Map<String, String> parsed = new HashMap<>();
    private final java.util.List<ZipFile> zips = new java.util.ArrayList<>();
    private final java.util.List<Path> directories = new java.util.ArrayList<>();

    private ClassFileAccessReader() {
    }

    /** Opens a jar or directory of class files. */
    public static ClassFileAccessReader of(Path path) {
        ClassFileAccessReader reader = new ClassFileAccessReader();
        reader.add(path);
        return reader;
    }

    /** Adds another jar or directory; later sources win on conflict. */
    public void add(Path path) {
        try {
            if (Files.isDirectory(path)) {
                directories.add(path);
            } else {
                zips.add(new ZipFile(path.toFile()));
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot open class source " + path, e);
        }
    }

    @Override
    public OptionalInt classAccess(String internalName) {
        parse(internalName);
        return classCache.getOrDefault(internalName, OptionalInt.empty());
    }

    @Override
    public OptionalInt fieldAccess(String owner, String name, String descriptor) {
        parse(owner);
        return memberCache.getOrDefault(memberKey(owner, name, descriptor, false), OptionalInt.empty());
    }

    @Override
    public OptionalInt methodAccess(String owner, String name, String descriptor) {
        parse(owner);
        return memberCache.getOrDefault(memberKey(owner, name, descriptor, true), OptionalInt.empty());
    }

    @Override
    public java.util.Optional<String> recordCanonicalConstructorDescriptor(String internalName) {
        parse(internalName);
        return java.util.Optional.ofNullable(recordCanonical.get(internalName));
    }

    /** Number of classes successfully read from a source; useful in self-checks. */
    public int parsedClassCount() {
        return classCache.size();
    }

    @Override
    public void close() {
        for (ZipFile zip : zips) {
            try {
                zip.close();
            } catch (IOException ignored) {
                // Closing a read-only cache; nothing useful to do.
            }
        }
        zips.clear();
        directories.clear();
    }

    private static String memberKey(String owner, String name, String descriptor, boolean method) {
        return (method ? "M|" : "F|") + owner + "|" + name + "|" + descriptor;
    }

    private void parse(String internalName) {
        if (parsed.containsKey(internalName)) {
            return;
        }
        parsed.put(internalName, internalName);

        byte[] bytes = readBytes(internalName);
        if (bytes == null) {
            return;
        }

        try (DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(bytes))) {
            ClassFileAccess access = ParsedClass.read(in, internalName);
            classCache.put(internalName, OptionalInt.of(access.classAccess()));

            access.members().forEach((key, value) -> memberCache.put(key, OptionalInt.of(value)));
            if (access.recordCanonical() != null) {
                recordCanonical.put(internalName, access.recordCanonical());
            }
        } catch (IOException | RuntimeException e) {
            // A malformed or unsupported class file must not take the translation down; report "unknown" instead so
            // that the strict path in AccessTransformerEmitter decides what to do about it.
            classCache.remove(internalName);
        }
    }

    private byte[] readBytes(String internalName) {
        for (Path directory : directories) {
            Path file = directory.resolve(internalName + ".class");
            if (Files.isRegularFile(file)) {
                try {
                    return Files.readAllBytes(file);
                } catch (IOException ignored) {
                    return null;
                }
            }
        }
        for (ZipFile zip : zips) {
            ZipEntry entry = zip.getEntry(internalName + ".class");
            if (entry != null) {
                try (InputStream in = zip.getInputStream(entry)) {
                    return in.readAllBytes();
                } catch (IOException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * The slice of a class file this translator needs. {@code recordCanonical} is the canonical
     * constructor descriptor {@code (...)V} of a record, or null for a non-record class.
     */
    private record ClassFileAccess(int classAccess, Map<String, Integer> members, String recordCanonical) {}

    /**
     * Reads {@code access_flags} plus the flags of every field and method.
     *
     * <p>Only the constant pool is decoded properly; every other attribute is
     * skipped by length, which is all that {@code access_flags} requires.
     */
    private static final class ParsedClass {

        static ClassFileAccess read(DataInputStream in, String internalName) throws IOException {
            if (in.readInt() != 0xCAFEBABE) {
                throw new IOException("Not a class file: " + internalName);
            }
            in.readUnsignedShort(); // minor_version
            in.readUnsignedShort(); // major_version

            int constantPoolCount = in.readUnsignedShort();
            String[] utf8 = new String[constantPoolCount];

            for (int i = 1; i < constantPoolCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();
                    case 3, 4 -> in.skipBytes(4);
                    case 5, 6 -> {
                        in.skipBytes(8);
                        i++; // long and double occupy two constant pool slots
                    }
                    case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                    case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                    case 15 -> in.skipBytes(3);
                    default -> throw new IOException("Unknown constant pool tag " + tag + " in " + internalName);
                }
            }

            int classAccess = in.readUnsignedShort();
            in.readUnsignedShort(); // this_class
            in.readUnsignedShort(); // super_class

            int interfaceCount = in.readUnsignedShort();
            in.skipBytes(interfaceCount * 2);

            Map<String, Integer> members = new HashMap<>();
            readMembers(in, utf8, internalName, members, false);
            readMembers(in, utf8, internalName, members, true);

            // Class attributes: the Record attribute (JVMS 4.7.30) lists the record components in
            // declaration order, so the canonical constructor's descriptor is their concatenated
            // descriptors followed by V. Fabric's class tweaker widens that constructor when a
            // record class is made accessible (measured 2026-12-19, AccessWidenerClassVisitor.visitEnd
            // applies AccessWidener.getCanonicalConstructorAccess() when desc == recordDescriptor).
            String recordCanonical = null;
            int classAttributeCount = in.readUnsignedShort();
            for (int i = 0; i < classAttributeCount; i++) {
                int attributeNameIndex = in.readUnsignedShort();
                long length = in.readInt() & 0xFFFFFFFFL;
                if ("Record".equals(utf8[attributeNameIndex])) {
                    int components = in.readUnsignedShort();
                    StringBuilder descriptor = new StringBuilder("(");
                    for (int c = 0; c < components; c++) {
                        in.readUnsignedShort(); // component name
                        descriptor.append(utf8[in.readUnsignedShort()]);
                        skipAttributes(in);
                    }
                    descriptor.append(")V");
                    recordCanonical = descriptor.toString();
                } else {
                    skipFully(in, length);
                }
            }
            return new ClassFileAccess(classAccess, members, recordCanonical);
        }

        private static void readMembers(DataInputStream in, String[] utf8, String owner, Map<String, Integer> members,
                boolean methods) throws IOException {
            int count = in.readUnsignedShort();
            for (int i = 0; i < count; i++) {
                int access = in.readUnsignedShort();
                String name = utf8[in.readUnsignedShort()];
                String descriptor = utf8[in.readUnsignedShort()];
                members.put(memberKey(owner, name, descriptor, methods), access);
                skipAttributes(in);
            }
        }

        private static void skipAttributes(DataInputStream in) throws IOException {
            int attributeCount = in.readUnsignedShort();
            for (int i = 0; i < attributeCount; i++) {
                in.readUnsignedShort(); // attribute_name_index
                long length = in.readInt() & 0xFFFFFFFFL;
                skipFully(in, length);
            }
        }

        private static void skipFully(DataInputStream in, long length) throws IOException {
            long remaining = length;
            while (remaining > 0) {
                long skipped = in.skip(remaining);
                if (skipped <= 0) {
                    if (in.read() < 0) {
                        throw new IOException("Unexpected end of class file");
                    }
                    skipped = 1;
                }
                remaining -= skipped;
            }
        }
    }
}
