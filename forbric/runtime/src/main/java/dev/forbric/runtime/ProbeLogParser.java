package dev.forbric.runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析运行时探针输出。
 *
 * <p>探针每行形如：
 * <pre>
 * FORBRIC_PROBE seq=3 event=FMLCommonSetupEvent.dispatch thread=Worker-Main-1 micros=123456 millis=1712345678901 detail=container=forbricprobe
 * </pre>
 *
 * <h2>字段顺序与含空格的值（契约，不是实现细节）</h2>
 *
 * <p>前缀之后是<b>固定顺序</b>的字段：
 * {@code seq= event= thread= micros= millis=}，其后可选一个<b>必须位于行尾</b>的
 * {@code detail=}（{@code detail} 的取值可以含空格，因为它是行的剩余部分）。
 *
 * <p>{@code thread} 也<b>可以含空格</b>——这是实测事实而不是假想：
 * 专用服务端的线程名就是字面量 {@code Server thread}，证据日志
 * {@code probe/evidence/neoforge-p08-20261006-144537.log} 里有该写法的行。
 * 因此<b>不能</b>按空白切分整个 payload：那样会把 {@code thread=Server} 截断成
 * {@code Server}（进而让"是否为主线程"的判断永远不成立），并把 {@code detail} 截成第一个 token。
 *
 * <p>本解析器的做法：先用<b>带前导空格的标签</b>（{@code " seq="}、{@code " event="} …）
 * 定位字段，再用后一个标签的位置切出取值。因为标签本身以空格开头，
 * 取值里只要不再出现下一个标签，含空格也不会被切断；标签之前的取值长度由
 * {@code micros}/{@code millis} 的整数解析做了交叉校验（解析失败即报错）。
 *
 * <h2>失败要吵闹</h2>
 *
 * <p>一行以 {@link #PREFIX} 开头就意味着"它自称是探针行"。若它的形状不是上述契约
 * （字段缺失、顺序颠倒、出现未知字段、行尾有多余 token、必填字段为空），
 * 本解析器<b>不会</b>退化成"尽力解析"或静默截断，而是记一条
 * {@link Result#problems()} 并丢弃该行。旧的"按空白切分"实现正是静默截断的来源。
 *
 * <p>容忍噪声的边界仅限<b>非探针行</b>与 {@code null}：真实 Minecraft 日志里有大量
 * 其它内容，那些行直接忽略。探针可能新增字段这一预期由"固定顺序 + 未知标签即报错"承担：
 * 新增字段必须同时更新本解析器与探针，而不是让解析器悄悄丢字段。
 */
public final class ProbeLogParser {

    /** 探针行的固定前缀。 */
    public static final String PREFIX = "FORBRIC_PROBE";

    /** {@code detail} 之前必须出现的字段标签，按出现顺序。 */
    private static final String[] REQUIRED_LABELS = {"seq", "event", "thread", "micros", "millis"};

    /** {@code detail} 字段标签；它必须位于行尾。 */
    private static final String DETAIL_LABEL = "detail";

    /** 解析结果。 */
    public record Result(List<ProbeObservation> observations, List<String> problems) {

        public Result {
            observations = List.copyOf(observations);
            problems = List.copyOf(problems);
        }

        public boolean isEmpty() {
            return observations.isEmpty();
        }
    }

    private ProbeLogParser() {
    }

    /** 解析多行日志。 */
    public static Result parse(List<String> lines) {
        List<ProbeObservation> observations = new ArrayList<>();
        List<String> problems = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null) {
                continue;
            }
            int at = line.indexOf(PREFIX);
            if (at < 0) {
                continue;
            }
            String payload = line.substring(at + PREFIX.length());
            try {
                observations.add(parseOne(payload));
            } catch (RuntimeException ex) {
                problems.add("line " + (i + 1) + ": " + ex.getMessage() + " :: " + line.trim());
            }
        }

        observations.sort((a, b) -> Integer.compare(a.seq(), b.seq()));
        return new Result(observations, problems);
    }

    /**
     * 解析前缀之后的 payload。
     *
     * <p>可见性放宽到包内，供自检直接检查"含空格取值"的切分行为。
     */
    static ProbeObservation parseOne(String payload) {
        String text = payload == null ? "" : payload;
        if (text.isEmpty()) {
            throw new IllegalArgumentException("探针行为空：前缀之后没有任何字段");
        }

        // ① detail 位于行尾：先按它的标签把它切掉。此时 text 只剩固定顺序的五个字段。
        String base = text;
        String detail = "";
        int detailAt = text.indexOf(" " + DETAIL_LABEL + "=");
        if (detailAt >= 0) {
            base = text.substring(0, detailAt);
            detail = text.substring(detailAt + DETAIL_LABEL.length() + 2);
            for (String label : REQUIRED_LABELS) {
                if (detail.contains(" " + label + "=")) {
                    throw new IllegalArgumentException(
                            "detail 取值里出现了字段标签 \"" + label + "=\"；detail 必须是行的剩余部分，"
                                    + "字段不能出现在 detail 之后");
                }
            }
        }

        // ② 固定顺序的标签必须都在，且按顺序出现；否则说明这行不是契约形状。
        int[] positions = new int[REQUIRED_LABELS.length];
        for (int i = 0; i < REQUIRED_LABELS.length; i++) {
            positions[i] = base.indexOf(" " + REQUIRED_LABELS[i] + "=");
        }
        for (int i = 0; i < positions.length; i++) {
            if (positions[i] < 0) {
                throw new IllegalArgumentException("缺少字段 \"" + REQUIRED_LABELS[i] + "=\"");
            }
            if (i > 0 && positions[i] < positions[i - 1]) {
                throw new IllegalArgumentException("字段顺序错误：\"" + REQUIRED_LABELS[i]
                        + "=\" 出现在 \"" + REQUIRED_LABELS[i - 1] + "=\" 之前");
            }
        }

        String seqText = extract(base, positions[0], REQUIRED_LABELS[0], positions[1]);
        String event = extract(base, positions[1], REQUIRED_LABELS[1], positions[2]);
        String thread = extract(base, positions[2], REQUIRED_LABELS[2], positions[3]);
        String microsText = extract(base, positions[3], REQUIRED_LABELS[3], positions[4]);
        String millisText = extract(base, positions[4], REQUIRED_LABELS[4], base.length());

        String prefixText = positions[0] == 0 ? "" : base.substring(0, positions[0]).trim();
        if (!prefixText.isEmpty()) {
            throw new IllegalArgumentException("探针前缀之后出现无法识别的文本：\"" + prefixText + "\"");
        }

        int seq = parseSignedInt("seq", seqText);
        long micros = parseDecimal("micros", microsText);
        long millis = parseDecimal("millis", millisText);

        if (seq < 0) {
            throw new IllegalArgumentException("seq 必须是非负整数：" + quote(seqText));
        }
        if (event.isBlank()) {
            throw new IllegalArgumentException("event 不能为空（seq=" + seq + "）");
        }
        if (thread.isBlank()) {
            throw new IllegalArgumentException("thread 不能为空（seq=" + seq + "）");
        }
        return new ProbeObservation(seq, event, thread, micros, millis, detail);
    }

    private static int parseSignedInt(String label, String value) {
        long parsed = parseDecimal(label, value);
        if (parsed < Integer.MIN_VALUE || parsed > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("字段 \"" + label + "=\" 超出 int 范围：" + quote(value));
        }
        return (int) parsed;
    }

    /** 取标签取值：标签自身的起始位置到下一个标签（或行尾）之间的原文。 */
    private static String extract(String base, int labelAt, String label, int nextAt) {
        if (nextAt < labelAt) {
            throw new IllegalArgumentException("字段 \"" + label + "=\" 的顺序与契约不符");
        }
        int valueAt = labelAt + label.length() + 2;
        if (valueAt > nextAt) {
            throw new IllegalArgumentException("字段 \"" + label + "=\" 后面缺少取值");
        }
        return base.substring(valueAt, nextAt);
    }

    /** 十进制数值字段：出现空白说明"下一个标签"不在预期位置，必须报错而不是静默截断。 */
    private static long parseDecimal(String label, String value) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException("字段 \"" + label + "=\" 后面缺少取值");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '-' ? i != 0 : (c < '0' || c > '9')) {
                throw new IllegalArgumentException("字段 \"" + label + "=\" 不是整数：" + quote(value));
            }
        }
        return Long.parseLong(value);
    }

    private static String quote(String value) {
        return "\"" + value + "\"";
    }
}
