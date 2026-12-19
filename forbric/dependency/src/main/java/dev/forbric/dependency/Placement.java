package dev.forbric.dependency;

/**
 * 一个输入模组在求解结果中的落位。
 *
 * @param modId      模组 id（元数据未声明时为空串）
 * @param version    声明的版本原文
 * @param sourcePath 来源元数据文件（工作区相对路径）
 * @param included   是否进入本次求解的"在场集合"
 * @param index      在有序列表中的 0 起下标；未纳入排序时为 {@code -1}
 * @param note       人类可读说明（端侧筛选原因、未声明 id、处于依赖环中等），无说明为空串
 */
public record Placement(
        String modId,
        String version,
        String sourcePath,
        boolean included,
        int index,
        String note) {

    public Placement {
        modId = modId == null ? "" : modId;
        version = version == null ? "" : version;
        sourcePath = sourcePath == null ? "" : sourcePath;
        note = note == null ? "" : note;
    }

    /** 展示用身份：{@code modId@version}，缺失 id 时退回来源路径。 */
    public String display() {
        if (modId.isEmpty()) {
            return "<无 id>@" + sourcePath;
        }
        return version.isEmpty() ? modId : modId + "@" + version;
    }

    @Override
    public String toString() {
        return (included ? "#" + index + " " : "- ") + display()
                + (note.isEmpty() ? "" : " (" + note + ")");
    }
}
