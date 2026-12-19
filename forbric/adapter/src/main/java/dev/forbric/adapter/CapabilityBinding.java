package dev.forbric.adapter;

import dev.forbric.core.Capability;
import dev.forbric.core.CapabilityKind;
import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Side;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 把一类 {@link CapabilityKind} 绑定到本适配器<b>实际如何提供</b>它。
 *
 * <p>绑定形态取值见 {@link BindingSource}：{@code NATIVE} / {@code SYNTHETIC} / {@code ABSENT}。
 * 允许哪些形态<b>不是</b>本类硬编码的，而是从 {@link Capability} 登记表推导：
 * {@link #bindableFor(Framework, CapabilityKind)} 只接受登记项中
 * {@link MappingStatus#usableForImplementation()} 为真的状态。
 *
 * <p>因此以下情况会在构造期直接抛异常，而不是默默接受：
 * <ul>
 *   <li>对某个能力声明 {@code NATIVE}，但能力登记表里它根本没有登记，或登记的
 *       状态是 {@code APPROX} / {@code UNSUPPORTED} / {@code UNKNOWN}
 *       —— 基线 §3.1 “unknown 在补齐证据前禁止作为实现前提”、§5 第 5 条
 *       “只实现 native 和经明确设计的 synthetic”；</li>
 *   <li>声明 {@code SYNTHETIC}，但融合层（{@link Framework#SHARED}）没有为该能力登记 synthetic 定义
 *       —— 基线 §3.1 要求 synthetic 必须写出触发条件、依赖节点与重复/失败行为；</li>
 *   <li>声明 {@code ABSENT} 又不给出理由 —— 基线 §3.1 “空白不代表不支持”，缺席必须可解释。</li>
 * </ul>
 *
 * @param kind    能力类别
 * @param binding 绑定形态
 * @param symbol  支撑该绑定的平台符号（{@code ABSENT} 时写被判定为不足的符号或“无”）
 * @param node    该绑定实际生效的主要生命周期节点
 * @param side    生效端
 * @param note    差异/触发定义/缺席原因；{@code NATIVE} 也允许写兼容性说明
 */
public record CapabilityBinding(
        CapabilityKind kind,
        BindingSource binding,
        String symbol,
        LifecycleNode node,
        Side side,
        String note) {

    /** 紧凑构造器：归一化 null，并把“形态是否自洽”作为硬校验。 */
    public CapabilityBinding {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(binding, "binding");
        symbol = Objects.requireNonNullElse(symbol, "");
        node = Objects.requireNonNullElse(node, LifecycleNode.UNMAPPED);
        side = Objects.requireNonNullElse(side, Side.UNKNOWN);
        note = Objects.requireNonNullElse(note, "");
        if (symbol.isBlank()) {
            throw new IllegalArgumentException(
                    "能力绑定必须写明支撑符号（" + kind + "/" + binding + "）；"
                        + "空符号无法与运行时探针比对（基线 §3 登记格式要求 symbol 非空）");
        }
        if (note.isBlank()) {
            throw new IllegalArgumentException(
                    "能力绑定必须给出兼容性说明（" + kind + "/" + binding + "）；"
                        + "基线 §1.3 第 2 条：空白不代表不支持，也不代表兼容");
        }
        if (binding == BindingSource.ABSENT) {
            if (node.isCanonical()) {
                throw new IllegalArgumentException(
                        "ABSENT 绑定不得绑定到真实节点（" + kind + " -> " + node + "）；"
                            + "缺席能力没有主要触发节点，请用 LifecycleNode.UNMAPPED");
            }
        } else if (!node.isCanonical()) {
            throw new IllegalArgumentException(
                    "可实现的绑定必须绑定到规范节点（" + kind + "）；"
                        + LifecycleNode.UNMAPPED + " 是“尚未归位”的显式待办标记，"
                        + "不得当作真实阶段（基线 §1.3 第 1 条）");
        }
    }

    /** 原生绑定。 */
    public static CapabilityBinding nativeOf(CapabilityKind kind, String symbol,
            LifecycleNode node, Side side, String note) {
        return new CapabilityBinding(kind, BindingSource.NATIVE, symbol, node, side, note);
    }

    /** 融合层合成的绑定；{@code note} 必须写清触发定义（基线 §3.1）。 */
    public static CapabilityBinding syntheticOf(CapabilityKind kind, String symbol,
            LifecycleNode node, Side side, String note) {
        return new CapabilityBinding(kind, BindingSource.SYNTHETIC, symbol, node, side, note);
    }

    /** 明确缺席的绑定；{@code reason} 说明为什么没有等价能力。 */
    public static CapabilityBinding absentOf(CapabilityKind kind, String reason) {
        return new CapabilityBinding(kind, BindingSource.ABSENT, "无等价能力",
                LifecycleNode.UNMAPPED, Side.UNKNOWN, reason);
    }

    /** 对应的映射状态；{@code ABSENT} 返回空。 */
    public Optional<MappingStatus> status() {
        return Optional.ofNullable(binding.status());
    }

    /** 是否可以直接进入融合实现（{@code NATIVE} 或 {@code SYNTHETIC}）。 */
    public boolean implemented() {
        return binding != BindingSource.ABSENT;
    }

    /** 是否与给定的能力登记项一致。 */
    public boolean isAllowedBy(Capability declared) {
        Objects.requireNonNull(declared, "declared");
        return BindingSource.bindableFor(declared).contains(binding);
    }

    // ------------------------------------------------------------------
    // 与能力登记表对齐
    // ------------------------------------------------------------------

    /**
     * 为某个平台推导“哪些框架的登记项算作它的能力来源”。
     *
     * <p>Fabric 的登记是按层拆分的：{@link Framework#FABRIC_LOADER} 提供 Loader 能力，
     * {@link Framework#FABRIC_API} 提供模块级能力（基线 §2.3 与能力登记表）。
     * 若只认自身，fabric-loader 适配器连 RELOAD、REGISTRY 都无法登记，
     * 而那只是能力在另一层被提供——能力本身并没有消失。因此这里显式登记来源关系。
     */
    private static List<Framework> providersOf(Framework framework) {
        Objects.requireNonNull(framework, "framework");
        return switch (framework) {
            case FABRIC_LOADER -> List.of(Framework.FABRIC_LOADER, Framework.FABRIC_API);
            case FABRIC_API -> List.of(Framework.FABRIC_API, Framework.FABRIC_LOADER);
            default -> List.of(framework);
        };
    }

    /**
     * 该 (平台, 能力) 组合在能力登记表里实际存在的映射状态（含 {@code UNSUPPORTED} / {@code UNKNOWN}）。
     *
     * <p>用于诊断：为什么某个绑定形态不被允许。
     */
    public static Set<MappingStatus> declaredStatuses(Framework framework, CapabilityKind kind) {
        Objects.requireNonNull(kind, "kind");
        Set<MappingStatus> result = new LinkedHashSet<>();
        for (Framework provider : providersOf(framework)) {
            Capability.capabilityOf(provider, kind)
                    .ifPresent(capability -> result.add(capability.status()));
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * 该 (平台, 能力) 组合允许的绑定形态，直接由能力登记表推导。
     *
     * <p>空集表示：该组合在能力登记表里没有任何 {@code native}/{@code synthetic} 登记项，
     * 因此适配器必须如实声明 {@link BindingSource#ABSENT}。
     */
    public static Set<BindingSource> bindableFor(Framework framework, CapabilityKind kind) {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(kind, "kind");
        Set<BindingSource> result = new LinkedHashSet<>();
        for (Framework provider : providersOf(framework)) {
            Capability.capabilityOf(provider, kind)
                    .ifPresent(declared -> result.addAll(BindingSource.bindableFor(declared)));
        }
        return Collections.unmodifiableSet(result);
    }

    /** 某绑定形态是否被能力登记表允许。 */
    public static boolean isBindable(Framework framework, CapabilityKind kind, BindingSource binding) {
        Objects.requireNonNull(binding, "binding");
        return bindableFor(framework, kind).contains(binding);
    }

    /**
     * 校验一组绑定：种类不重复，且每个形态都得到能力登记表允许。
     *
     * <p>供 {@link PlatformAdapter} 实现方在构造适配器时调用。
     *
     * @return 以 {@link CapabilityKind} 为键的不可变映射
     */
    public static Map<CapabilityKind, CapabilityBinding> validateAll(
            Framework framework, List<CapabilityBinding> bindings) {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(bindings, "bindings");
        Map<CapabilityKind, CapabilityBinding> result = new EnumMap<>(CapabilityKind.class);
        for (CapabilityBinding declared : bindings) {
            Objects.requireNonNull(declared, "能力绑定列表包含 null");
            CapabilityBinding previous = result.put(declared.kind(), declared);
            if (previous != null) {
                throw new IllegalStateException("重复的能力绑定: " + framework + "/" + declared.kind());
            }
            requireBindable(framework, declared);
        }
        return Collections.unmodifiableMap(result);
    }

    /** 单个绑定的硬校验；违反即抛异常并说明是哪条规则。 */
    public static void requireBindable(Framework framework, CapabilityBinding declared) {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(declared, "declared");
        if (declared.binding() == BindingSource.ABSENT) {
            return;
        }
        Set<BindingSource> allowed = bindableFor(framework, declared.kind());
        if (!allowed.contains(declared.binding())) {
            throw new IllegalStateException("能力绑定不受能力登记表允许: " + framework + "/"
                    + declared.kind() + " 声明=" + declared.binding()
                    + "，登记状态=" + declaredStatuses(framework, declared.kind())
                    + "，允许形态=" + allowed
                    + "（基线 §5 第 5 条：只实现 native 与经明确设计的 synthetic；"
                    + "APPROX 必须显式暴露差异，UNSUPPORTED/UNKNOWN 不得偷偷降级）");
        }
    }

    /**
     * 校验适配器的全部绑定，并返回其中声明为 {@link BindingSource#ABSENT} 的能力类别。
     *
     * @return 缺席能力类别，按绑定映射的迭代顺序
     */
    public static List<CapabilityKind> absentKinds(Map<CapabilityKind, CapabilityBinding> bindings) {
        Objects.requireNonNull(bindings, "bindings");
        List<CapabilityKind> result = new java.util.ArrayList<>();
        for (Map.Entry<CapabilityKind, CapabilityBinding> entry : bindings.entrySet()) {
            if (entry.getValue().binding() == BindingSource.ABSENT) {
                result.add(entry.getKey());
            }
        }
        return List.copyOf(result);
    }

    @Override
    public String toString() {
        return kind + "=" + binding + "(" + node + ", " + side + ")";
    }
}
