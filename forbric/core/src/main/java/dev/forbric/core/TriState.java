package dev.forbric.core;

/**
 * 三态布尔。
 *
 * <p>用于 {@code cancellable} 一类字段：源码可能明确可取消、明确不可取消，
 * 也可能因为证据不足而只能记为 {@link #UNKNOWN}。用 {@code Boolean} 会把
 * “未核实”和“否”混淆，因此单独建模。
 */
public enum TriState {
    TRUE,
    FALSE,
    UNKNOWN;

    /** 把可空的 {@link Boolean} 转成三态。 */
    public static TriState of(Boolean value) {
        if (value == null) {
            return UNKNOWN;
        }
        return value ? TRUE : FALSE;
    }

    /** 转回可空 {@link Boolean}；{@link #UNKNOWN} 返回 {@code null}。 */
    public Boolean toBoolean() {
        return switch (this) {
            case TRUE -> Boolean.TRUE;
            case FALSE -> Boolean.FALSE;
            case UNKNOWN -> null;
        };
    }
}
