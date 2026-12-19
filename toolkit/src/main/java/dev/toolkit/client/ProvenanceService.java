package dev.toolkit.client;

import dev.toolkit.core.ClassIndex;
import dev.toolkit.core.provenance.FieldReferences;

import java.lang.reflect.Field;
import java.util.Collection;

/**
 * Owns the one background build of the static field-reference index.
 *
 * <p>It is a second pass over the class-name set that {@link IndexService}
 * already discovered, run on the same daemon thread, and it is published through
 * a volatile so the screen can keep rendering while it builds. The measured time
 * is printed once as {@code [ToolkitRefs]} and is the number the author panel and
 * the evidence quote - there is no guessed performance number anywhere.
 */
public final class ProvenanceService {

    private static volatile FieldReferences.Index index;
    private static volatile boolean building;
    private static volatile String error = "";
    private static volatile String progress = "";
    private static volatile int serial;

    private ProvenanceService() {}

    /** Called by {@link IndexService} on its index thread after the field index exists. */
    static void build(ClassLoader loader, Collection<String> classNames, long budgetMillis) {
        building = true;
        progress = I18n.s("toolkit.readers.scanning", 0, classNames.size());
        long started = System.currentTimeMillis();
        try {
            int[] lastLogged = {0};
            FieldReferences.Index built = FieldReferences.scan(loader, classNames, budgetMillis,
                    update -> {
                        progress = I18n.s("toolkit.readers.progress", update.scanned(),
                                update.total(), update.references(), update.millis());
                        if (update.scanned() - lastLogged[0] >= 2000) {
                            lastLogged[0] = update.scanned();
                            System.out.println("[ToolkitRefs] progress scanned=" + update.scanned()
                                    + "/" + update.total() + " refs=" + update.references()
                                    + " methods=" + update.readerMethods()
                                    + " ms=" + update.millis());
                        }
                    });
            index = built;
            serial++;
            System.out.println("[ToolkitRefs] classes=" + built.classCount()
                    + " scanned=" + built.classesScanned()
                    + " refs=" + built.refCount()
                    + " fieldsWithRefs=" + built.fieldsWithReaders()
                    + " methods=" + built.readerMethods()
                    + " missingClasses=" + built.missingClasses()
                    + " parseFailures=" + built.parseFailures()
                    + " complete=" + built.complete()
                    + (built.reason().isBlank() ? "" : " truncated={" + built.reason() + "}")
                    + " budget=" + budgetMillis + "ms"
                    + " in " + (System.currentTimeMillis() - started) + "ms");
        } catch (Throwable failure) {
            error = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            System.out.println("[ToolkitRefs] FAILED " + error);
        } finally {
            building = false;
            progress = "";
        }
    }

    public static FieldReferences.Index index() {
        return index;
    }

    public static boolean building() {
        return building;
    }

    public static String status() {
        FieldReferences.Index current = index;
        if (current != null) {
            return I18n.s("toolkit.readers.status", current.refCount(), current.classCount(),
                    current.millis(), current.complete() ? ""
                            : I18n.s("toolkit.readers.incomplete"));
        }
        if (!error.isEmpty()) {
            return I18n.s("toolkit.readers.failed", error);
        }
        if (building) {
            return progress.isEmpty() ? I18n.s("toolkit.readers.building") : progress;
        }
        return I18n.s("toolkit.readers.notbuilt");
    }

    public static int serial() {
        return serial;
    }

    public static String error() {
        return error;
    }

    public static FieldReferences.FieldReading reading(ClassIndex.FieldHit hit) {
        if (hit == null) {
            return null;
        }
        return reading(hit.className(), hit.fieldName(), hit.typeName());
    }

    public static FieldReferences.FieldReading reading(Field field) {
        if (field == null) {
            return null;
        }
        return reading(field.getDeclaringClass().getName(), field.getName(),
                dev.toolkit.core.Values.typeName(field.getType()));
    }

    public static FieldReferences.FieldReading reading(String className, String fieldName,
            String typeName) {
        FieldReferences.Index current = index;
        if (current == null) {
            return null;
        }
        return current.lookup(className, fieldName, typeName);
    }
}
