package dev.forbric.indexer;

import java.nio.file.Path;
import java.nio.file.Paths;

import dev.forbric.core.Framework;

/**
 * 索引器的一次运行参数。
 *
 * <p>刻意做成不可变值对象，使 {@code main} 只负责解析文本参数并把错误挡在门口；
 * 运行失败的原因不应在类型解析之后才暴露。
 */
public final class IndexerOptions {

    private final Path root;
    private final Path workspace;
    private final Framework framework;
    private final String artifact;
    private final String version;
    private final Path out;
    private final boolean includeInternal;
    private final int limit;

    private IndexerOptions(Path root, Path workspace, Framework framework, String artifact,
            String version, Path out, boolean includeInternal, int limit) {
        this.root = root;
        this.workspace = workspace;
        this.framework = framework;
        this.artifact = artifact;
        this.version = version;
        this.out = out;
        this.includeInternal = includeInternal;
        this.limit = limit;
    }

    /** 起始构建器。 */
    public static Builder builder() {
        return new Builder();
    }

    /** 源码根目录。 */
    public Path root() {
        return root;
    }

    /**
     * 证据路径的基准目录。
     *
     * <p>默认等于 {@link #root()}；当源码根只是工作区的一个子树
     * （例如 {@code E:\forbric\fabric-loader\src\main\java}）时，必须显式给出工作区，
     * 否则 {@code sourceEvidence.path} 会缺少仓库前缀，无法被工作区级校验器解析。
     */
    public Path workspace() {
        return workspace;
    }

    /** 该源码树所属平台。 */
    public Framework framework() {
        return framework;
    }

    /** artifact 名。 */
    public String artifact() {
        return artifact;
    }

    /** 精确版本。 */
    public String version() {
        return version;
    }

    /** 输出 JSON 路径。 */
    public Path out() {
        return out;
    }

    /** 是否关闭 internal/mixin 过滤。 */
    public boolean includeInternal() {
        return includeInternal;
    }

    /** 最多产出多少条记录；0 或负数表示不限制。 */
    public int limit() {
        return limit;
    }

    /** {@link IndexerOptions} 的可变构建器。 */
    public static final class Builder {

        private Path root;
        private Path workspace;
        private Framework framework = Framework.SHARED;
        private String artifact = "";
        private String version = "";
        private Path out;
        private boolean includeInternal;
        private int limit;

        private Builder() {
        }

        public Builder root(String value) {
            this.root = Paths.get(value);
            return this;
        }

        public Builder root(Path value) {
            this.root = value;
            return this;
        }

        public Builder workspace(String value) {
            this.workspace = Paths.get(value);
            return this;
        }

        public Builder workspace(Path value) {
            this.workspace = value;
            return this;
        }

        public Builder framework(Framework value) {
            this.framework = value;
            return this;
        }

        public Builder artifact(String value) {
            this.artifact = value;
            return this;
        }

        public Builder version(String value) {
            this.version = value;
            return this;
        }

        public Builder out(String value) {
            this.out = Paths.get(value);
            return this;
        }

        public Builder out(Path value) {
            this.out = value;
            return this;
        }

        public Builder includeInternal(boolean value) {
            this.includeInternal = value;
            return this;
        }

        public Builder limit(int value) {
            this.limit = value;
            return this;
        }

        /** 校验必填项后构造。 */
        public IndexerOptions build() {
            if (root == null) {
                throw new IllegalArgumentException("--root is required");
            }
            if (out == null) {
                throw new IllegalArgumentException("--out is required");
            }
            // 未显式给出工作区时退化为源码根：此时证据路径就是根内相对路径，
            // 与旧行为一致，不会让既有调用悄悄改变语义。
            Path effectiveWorkspace = workspace == null ? root : workspace;
            return new IndexerOptions(root, effectiveWorkspace, framework, artifact, version,
                    out, includeInternal, limit);
        }
    }
}
