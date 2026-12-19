package dev.forbric.startupagent;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads a live Minecraft screen and clicks a named widget through the screen's own mouse path.
 *
 * <p>This is the shared half of two capabilities:
 * <ul>
 *   <li>{@link ScreenInput}, the harness-only allowlisted dismisser / input script driver;</li>
 *   <li>{@link DebugAutoDismiss}, the debug jar that answers or suppresses non-official screens
 *       while a world-open flow is in progress.</li>
 * </ul>
 *
 * <p>Both must behave identically with respect to <b>what a button is</b> and <b>how a button is
 * pressed</b>, so there is exactly one implementation of each here. The click goes through the
 * screen's {@code mouseClicked}/{@code mouseReleased} first (the path a player's mouse takes,
 * including containers and panels) and falls back to the labelled widget's own
 * {@code mouseClicked}, which is what invokes that button's {@code onPress}. Nothing here guesses
 * a coordinate: the widget object and its label have already been read from the live screen.
 *
 * <p>Everything is reflection over the running game; the agent has no compile dependency on
 * Minecraft. Nothing here can throw out of a caller's method: a screen that cannot be read is
 * reported to the caller as an empty result, never as an aborted launch.
 */
final class ScreenProbe {
    private static final String COMPONENT_CLASS = "net.minecraft.network.chat.Component";
    private static final String WIDGET_CLASS = "net.minecraft.client.gui.components.AbstractWidget";
    private static final String SCREEN_CLASS = "net.minecraft.client.gui.screens.Screen";
    private static final String MOUSE_EVENT_CLASS = "net.minecraft.client.input.MouseButtonEvent";
    private static final String MOUSE_INFO_CLASS = "net.minecraft.client.input.MouseButtonInfo";

    /**
     * Labels that are never pressed, whatever a rule says. This is a property of the drivers, not
     * of a run: the task they exist for is "accept a warning", never "commit a destructive change".
     */
    static final List<String> DESTRUCTIVE_WORDS = List.of(
            "delete", "erase", "reset", "remove", "format", "discard", "overwrite",
            "destroy", "abandon", "uninstall", "wipe", "clear world");

    private static volatile Class<?> componentClass;
    private static volatile Class<?> widgetClass;
    private static volatile Class<?> screenClass;
    private static volatile Class<?> mouseEventClass;
    private static volatile Constructor<?> mouseEventConstructor;
    private static volatile boolean bound;

    /**
     * Diagnostic of the most recent {@link #click} call: which path answered (the screen's
     * mouseClicked or the widget's own handler) and the raw point that was used. Debug only;
     * read by {@link DebugAutoDismiss} to tell "the click did nothing" from "the click landed
     * somewhere else".
     */
    static volatile String lastClick = "";

    private ScreenProbe() {}

    /**
     * Looks up the game classes from the loader that defines them. Idempotent and safe to call
     * from either driver before its first observation.
     */
    static synchronized void bind(ClassLoader loader) throws Exception {
        if (bound) {
            return;
        }
        Class<?> component = Class.forName(COMPONENT_CLASS, false, loader);
        Class<?> widget = Class.forName(WIDGET_CLASS, false, loader);
        Class<?> screen = Class.forName(SCREEN_CLASS, false, loader);
        Class<?> mouseEvent = Class.forName(MOUSE_EVENT_CLASS, false, loader);
        Class<?> mouseInfo = Class.forName(MOUSE_INFO_CLASS, false, loader);
        Constructor<?> mouseEventCtor = mouseEvent.getConstructor(double.class, double.class, mouseInfo);
        componentClass = component;
        widgetClass = widget;
        screenClass = screen;
        mouseEventClass = mouseEvent;
        mouseEventConstructor = mouseEventCtor;
        bound = true;
    }

    static boolean isBound() {
        return bound;
    }

    /** A vanilla widget reachable from the live screen, with the label a player sees. */
    static final class WidgetInfo {
        final Object widget;
        final String label;
        final int x;
        final int y;
        final int width;
        final int height;
        /**
         * The point to hand to the screen's mouse path, in screen pixels. For a widget that is a
         * direct child of the screen this is its own centre. A widget held by a layout wrapper
         * may live in the wrapper's coordinate space (getX()/getY() are relative to it): then
         * this is the centre of the wrapper's on-screen bounds, when the wrapper publishes them.
         */
        final int screenX;
        final int screenY;

        WidgetInfo(Object widget, String label, int x, int y, int width, int height) {
            this(widget, label, x, y, width, height, x + Math.max(1, width) / 2,
                    y + Math.max(1, height) / 2);
        }

        WidgetInfo(Object widget, String label, int x, int y, int width, int height,
                   int screenX, int screenY) {
            this.widget = widget;
            this.label = label;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.screenX = screenX;
            this.screenY = screenY;
        }

        String describe() {
            return label + "@" + x + "," + y + " " + width + "x" + height;
        }
    }

    /** Everything the drivers know about the screen that is currently up. */
    static final class ScreenInfo {
        final String className;
        final String title;
        final List<String> texts;
        final List<WidgetInfo> widgets;
        final String fingerprint;
        /** True when a text-input widget is reachable from the screen. */
        final boolean hasTextInput;
        /** True when a list/selection widget is reachable from the screen. */
        final boolean hasSelectionList;

        ScreenInfo(String className, String title, List<String> texts, List<WidgetInfo> widgets,
                   boolean hasTextInput, boolean hasSelectionList) {
            this.className = className;
            this.title = title;
            this.texts = texts;
            this.widgets = widgets;
            this.hasTextInput = hasTextInput;
            this.hasSelectionList = hasSelectionList;
            this.fingerprint = className + "\u0000" + title + "\u0000" + labels(widgets);
        }

        /** The labels a player can see, in the order the widgets are drawn. */
        static String labels(List<WidgetInfo> widgets) {
            List<String> labels = new ArrayList<>();
            for (WidgetInfo widget : widgets) {
                labels.add(widget.label);
            }
            Collections.sort(labels);
            return String.join("\u0001", labels);
        }
    }

    /** Mutable structural flags collected while walking the screen graph. */
    private static final class Flags {
        boolean textInput;
        boolean selectionList;
    }

    /**
     * Reads the screen's class, title, component text and every reachable vanilla widget. Also
     * records whether the screen contains a text-input or selection-list widget, which is a
     * structural property of the live screen, not a per-mod fact.
     */
    static ScreenInfo inspect(Object screen) {
        String title = "";
        try {
            Method getTitle = screen.getClass().getMethod("getTitle");
            title = textOf(getTitle.invoke(screen));
        } catch (Throwable ignored) {
        }
        List<String> texts = new ArrayList<>();
        if (!title.isEmpty()) {
            texts.add(title);
        }
        List<WidgetInfo> widgets = new ArrayList<>();
        Flags flags = new Flags();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(screen, 0, seen, widgets, texts, true, flags);
        // Deduplicate widgets by object identity (a wrapper and a child traversal can reach the
        // same vanilla button) while preserving order.
        List<WidgetInfo> unique = new ArrayList<>();
        Set<Object> widgetSeen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (WidgetInfo widget : widgets) {
            if (widgetSeen.add(widget.widget)) {
                unique.add(widget);
            }
        }
        unique.sort(Comparator.comparingInt((WidgetInfo w) -> w.y).thenComparingInt(w -> w.x));
        return new ScreenInfo(screen.getClass().getName(), title,
                List.copyOf(new LinkedHashSet<>(texts)), List.copyOf(unique),
                flags.textInput, flags.selectionList);
    }

    /**
     * Walks the live screen graph: child containers first, then any vanilla widget held in a
     * field of a layout wrapper. Nothing mod-specific is named; any object that exposes
     * {@code children()} or holds a vanilla widget/component is read the same way.
     */
    private static void collect(Object object, int depth, Set<Object> seen, List<WidgetInfo> widgets,
                                List<String> texts, boolean isRoot, Flags flags) {
        if (object == null || depth > 8 || !seen.add(object)) {
            return;
        }
        noteStructure(object, flags);
        if (widgetClass.isInstance(object)) {
            addWidget(object, widgets, texts);
            return;
        }
        List<String> localTexts = new ArrayList<>();
        List<Object> localWidgets = new ArrayList<>();
        for (Class<?> type = object.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            Field[] fields;
            try {
                fields = type.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field field : fields) {
                try {
                    field.setAccessible(true);
                    Object value = field.get(object);
                    if (value == null) {
                        continue;
                    }
                    if (componentClass.isInstance(value)) {
                        localTexts.add(textOf(value));
                    } else if (widgetClass.isInstance(value)) {
                        localWidgets.add(value);
                    } else {
                        noteStructure(value, flags);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        texts.addAll(localTexts);
        for (Object widget : localWidgets) {
            addWidget(widget, widgets, localTexts, wrapperScreenPoint(object));
        }
        Method children = null;
        try {
            children = object.getClass().getMethod("children");
        } catch (Throwable ignored) {
        }
        if (children != null) {
            try {
                Object value = children.invoke(object);
                if (value instanceof Iterable<?> iterable) {
                    for (Object child : iterable) {
                        collect(child, depth + 1, seen, widgets, texts, false, flags);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (isRoot) {
            // Some screens keep their buttons in plain fields rather than children(); the field
            // scan above already found those widgets, so nothing more is needed here.
            for (WidgetInfo widget : widgets) {
                texts.add(widget.label);
            }
        }
    }

    /**
     * Structural classification of input widgets, by the game's own class names. A text box and a
     * selection list are the two shapes that require a human: no label-priority policy can fill
     * them in. This checks the whole hierarchy of the object, not one exact class, so a mod's
     * subclass of {@code EditBox} is detected without naming any mod.
     */
    private static void noteStructure(Object object, Flags flags) {
        if (object == null) {
            return;
        }
        for (Class<?> type = object.getClass(); type != null; type = type.getSuperclass()) {
            String name = type.getName();
            if (name.contains("EditBox") || name.contains("MultiLineEditBox")
                    || name.contains("TextField") || name.contains("TextInput")) {
                flags.textInput = true;
            }
            if (name.contains("SelectionList") || name.contains("ObjectSelectionList")
                    || name.contains("AbstractSelectionList")) {
                flags.selectionList = true;
            }
            if (type == Object.class) {
                break;
            }
        }
    }

    /**
     * The on-screen centre of a widget that is wrapped by a layout component. A layout wrapper
     * translates mouse events into its own coordinate space before handing them to the vanilla
     * widget, so the widget's getX()/getY() need not be screen pixels. Wrappers that publish
     * their on-screen rectangle (any no-arg getScreenBounds() returning an object with int
     * left/top/width/height fields) let us address the widget where the player actually sees
     * it. Returns null when the wrapper has no such rectangle.
     */
    private static int[] wrapperScreenPoint(Object wrapper) {
        if (wrapper == null) {
            return null;
        }
        for (Class<?> type = wrapper.getClass(); type != null && type != Object.class;
             type = type.getSuperclass()) {
            try {
                Method bounds = type.getDeclaredMethod("getScreenBounds");
                if (bounds.getParameterCount() != 0) {
                    continue;
                }
                bounds.setAccessible(true);
                Object rect = bounds.invoke(wrapper);
                if (rect == null) {
                    continue;
                }
                int[] point = rectCentre(rect);
                if (point != null) {
                    return point;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static int[] rectCentre(Object rect) {
        try {
            Class<?> type = rect.getClass();
            int left = ((Number) type.getField("left").get(rect)).intValue();
            int top = ((Number) type.getField("top").get(rect)).intValue();
            int width = ((Number) type.getField("width").get(rect)).intValue();
            int height = ((Number) type.getField("height").get(rect)).intValue();
            if (width > 0 && height > 0) {
                return new int[] {left + width / 2, top + height / 2};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void addWidget(Object widget, List<WidgetInfo> widgets, List<String> fallbackTexts) {
        addWidget(widget, widgets, fallbackTexts, null);
    }

    private static void addWidget(Object widget, List<WidgetInfo> widgets, List<String> fallbackTexts,
                                  int[] screenPoint) {
        try {
            String label = textOf(widgetClass.getMethod("getMessage").invoke(widget));
            if (label.isEmpty() && !fallbackTexts.isEmpty()) {
                label = fallbackTexts.get(0);
            }
            Method getX = widgetClass.getMethod("getX");
            Method getY = widgetClass.getMethod("getY");
            Method getWidth = widgetClass.getMethod("getWidth");
            Method getHeight = widgetClass.getMethod("getHeight");
            Field active = widgetClass.getField("active");
            Field visible = widgetClass.getField("visible");
            if (!active.getBoolean(widget) || !visible.getBoolean(widget)) {
                return;
            }
            int x = ((Number) getX.invoke(widget)).intValue();
            int y = ((Number) getY.invoke(widget)).intValue();
            int width = ((Number) getWidth.invoke(widget)).intValue();
            int height = ((Number) getHeight.invoke(widget)).intValue();
            if (screenPoint != null) {
                widgets.add(new WidgetInfo(widget, label, x, y, width, height,
                        screenPoint[0], screenPoint[1]));
            } else {
                widgets.add(new WidgetInfo(widget, label, x, y, width, height));
            }
        } catch (Throwable ignored) {
        }
    }

    static String textOf(Object component) {
        if (component == null) {
            return "";
        }
        try {
            return String.valueOf(componentClass.getMethod("getString").invoke(component));
        } catch (Throwable ignored) {
            return String.valueOf(component);
        }
    }

    static List<String> labels(ScreenInfo info) {
        List<String> labels = new ArrayList<>();
        for (WidgetInfo widget : info.widgets) {
            if (!widget.label.isBlank()) {
                labels.add(widget.label);
            }
        }
        return labels;
    }

    /**
     * True when the widget is a toggle (checkbox/switch) rather than a command button. A toggle
     * labelled "Apply Fixes" is not a button that applies anything: clicking it flips a state.
     * Escalation therefore enables such a toggle only when it is off, then submits.
     */
    static boolean isToggle(Object widget) {
        if (widget == null) {
            return false;
        }
        for (Class<?> type = widget.getClass(); type != null; type = type.getSuperclass()) {
            String name = type.getName();
            if (name.contains("Checkbox") || name.contains("CheckBox") || name.contains("Toggle")) {
                return true;
            }
            if (type == Object.class) {
                break;
            }
        }
        return false;
    }

    /**
     * Reads a toggle's checked state reflectively. Returns true ("assume on") when the state
     * cannot be read: escalation must never flip a toggle it cannot understand.
     */
    static boolean isChecked(Object widget) {
        if (widget == null) {
            return true;
        }
        for (Class<?> type = widget.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Method method = type.getDeclaredMethod("isChecked");
                method.setAccessible(true);
                Object value = method.invoke(widget);
                if (value instanceof Boolean checked) {
                    return checked;
                }
            } catch (Throwable ignored) {
            }
            if (type == Object.class) {
                break;
            }
        }
        return true;
    }

    static boolean isDestructiveLabel(String label) {        String lower = label.toLowerCase(Locale.ROOT);
        for (String word : DESTRUCTIVE_WORDS) {
            if (lower.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A screen that talks about deleting/resetting/removing something is never auto-dismissed, even
     * when its "Yes"/"Continue" button is on a configured allowlist. The allowlist says which
     * warning can be accepted; this says which screen must never be, so a mis-written rule cannot
     * confirm a destructive action.
     */
    static boolean hasDestructiveText(ScreenInfo info) {
        for (String text : info.texts) {
            if (text != null && isDestructiveLabel(text)) {
                return true;
            }
        }
        return false;
    }

    static Object newMouseEvent(int x, int y) throws Exception {
        Class<?> mouseInfoClass = mouseEventConstructor.getParameterTypes()[2];
        Constructor<?> infoConstructor = mouseInfoClass.getConstructor(int.class, int.class);
        Object info = infoConstructor.newInstance(0, 0);
        return mouseEventConstructor.newInstance((double) x, (double) y, info);
    }

    /**
     * Clicks a widget. The screen's own click path is used first, so the event travels exactly as
     * a real mouse press would (containers, panels, hit-testing). If the screen reports that
     * nothing consumed it, the widget's own handler is invoked directly - still an in-game click
     * on a widget whose label has been read from the live screen, never a blind coordinate.
     */
    static boolean click(Object screen, WidgetInfo target) {
        int x = target.x + Math.max(1, target.width) / 2;
        int y = target.y + Math.max(1, target.height) / 2;
        int screenX = target.screenX;
        int screenY = target.screenY;
        try {
            Object event = newMouseEvent(screenX, screenY);
            boolean consumed = Boolean.TRUE.equals(screenClass.getMethod("mouseClicked", mouseEventClass, boolean.class)
                    .invoke(screen, event, false));
            try {
                screenClass.getMethod("mouseReleased", mouseEventClass).invoke(screen, event);
            } catch (Throwable ignored) {
            }
            if (consumed) {
                lastClick = "label=" + target.label + " screenX=" + screenX + " screenY=" + screenY
                        + " localX=" + x + " localY=" + y
                        + " consumed=true direct=not-tried";
                return true;
            }
            // The widget's own handler works in the wrapper's coordinate space: hand it the
            // widget-local centre, not the screen point that the screen path was given.
            Object localEvent = newMouseEvent(x, y);
            boolean direct = Boolean.TRUE.equals(widgetClass.getMethod("mouseClicked", mouseEventClass, boolean.class)
                    .invoke(target.widget, localEvent, false));
            try {
                widgetClass.getMethod("mouseReleased", mouseEventClass).invoke(target.widget, localEvent);
            } catch (Throwable ignored) {
            }
            lastClick = "label=" + target.label + " screenX=" + screenX + " screenY=" + screenY
                    + " localX=" + x + " localY=" + y
                    + " consumed=false direct=" + direct;
            return direct;
        } catch (Throwable t) {
            lastClick = "label=" + target.label + " screenX=" + screenX + " screenY=" + screenY
                    + " localX=" + x + " localY=" + y + " exception=" + t;
            return false;
        }
    }

    /** Clicks a raw coordinate through the screen's own mouse path (used by the input script). */
    static boolean clickAt(Object screen, double x, double y) {
        try {
            Object event = newMouseEvent((int) x, (int) y);
            Object consumed = screenClass.getMethod("mouseClicked", mouseEventClass, boolean.class)
                    .invoke(screen, event, false);
            try {
                screenClass.getMethod("mouseReleased", mouseEventClass).invoke(screen, event);
            } catch (Throwable ignored) {
            }
            return Boolean.TRUE.equals(consumed);
        } catch (Throwable t) {
            return false;
        }
    }
}
