package dev.toolkit.client.surgery;

import net.neoforged.neoforgespi.transformation.ClassProcessorProvider;

/**
 * Service entry point for the FML 11 transform SPI.
 *
 * <p>The jar declares this class in
 * {@code META-INF/services/net.neoforged.neoforgespi.transformation.ClassProcessorProvider}.
 * The loader builds its processor set before the transforming class loader
 * exists, so the profile is read while game classes are still bytes.
 */
public final class SurgeryProcessorProvider implements ClassProcessorProvider {

    @Override
    public void createProcessors(Context context, Collector collector) {
        collector.add(new SurgeryClassProcessor());
    }
}
