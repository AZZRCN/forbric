package dev.toolkit.client.reload;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * A pure-delegation {@link ResourceManager} that records what was asked for.
 *
 * <p>It is installed only for the map-building reload, and only in front of the
 * listener it belongs to: {@code getResource} is forwarded unchanged, the result
 * is returned unchanged, and no caching is added or removed. The map therefore
 * describes reads the real reload actually made.
 */
final class RecordingResourceManager implements ResourceManager {

    private final ResourceManager delegate;
    private final ReloadRecorder recorder;

    RecordingResourceManager(ResourceManager delegate, ReloadRecorder recorder) {
        this.delegate = delegate;
        this.recorder = recorder;
    }

    @Override
    public Optional<Resource> getResource(Identifier location) {
        this.recorder.readResource(location.toString());
        return this.delegate.getResource(location);
    }

    @Override
    public List<Resource> getResourceStack(Identifier location) {
        this.recorder.readResource(location.toString());
        return this.delegate.getResourceStack(location);
    }

    @Override
    public Map<Identifier, Resource> listResources(String directory, Predicate<Identifier> filter) {
        Map<Identifier, Resource> result = this.delegate.listResources(directory, filter);
        this.recorder.readDirectory(directory);
        for (Identifier id : result.keySet()) {
            this.recorder.readResource(id.toString());
        }
        return result;
    }

    @Override
    public Map<Identifier, List<Resource>> listResourceStacks(String directory,
            Predicate<Identifier> filter) {
        Map<Identifier, List<Resource>> result = this.delegate.listResourceStacks(directory, filter);
        this.recorder.readDirectory(directory);
        for (Identifier id : result.keySet()) {
            this.recorder.readResource(id.toString());
        }
        return result;
    }

    @Override
    public Set<String> getNamespaces() {
        Set<String> namespaces = this.delegate.getNamespaces();
        this.recorder.readNamespaces(namespaces);
        return namespaces;
    }

    @Override
    public Stream<PackResources> listPacks() {
        this.recorder.readPackList();
        return this.delegate.listPacks();
    }
}
