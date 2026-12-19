package dev.forbric.platform.neoforge.fabric;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把 {@code fabric.mod.json} 里的 entrypoint 目标字符串变成可调用对象。
 *
 * <h2>为什么是反射而不是直接 import</h2>
 * 入口点接口（{@code net.fabricmc.api.ModInitializer} 等）属于 <b>shim</b>，不属于
 * Forbric 运行时。真实 Fabric 模组是按<b>二进制名</b>实现的，而 shim 的包路径与真实
 * Fabric Loader 并不完全一致（{@code PreLaunchEntrypoint} 就是一个例子）。
 * 因此这里按名解析接口、按名解析方法：{@link FabricEntrypointKind#interfaceCandidates()}
 * 给出候选真名，命中哪个就用哪个。这样运行时既不依赖 shim 的内部类型，也能同时兼容真名。
 *
 * <h2>语义对齐</h2>
 * 目标字符串的解析规则与 Fabric Loader 的 {@code DefaultLanguageAdapter} 一致
 * （{@code fabric-loader/src/main/java/net/fabricmc/loader/impl/util/DefaultLanguageAdapter.java}）：
 * <ul>
 *   <li>{@code a.b.C} —— {@code C} 必须实现目标接口，用无参构造器实例化；</li>
 *   <li>{@code a.b.C::method} —— 静态方法直接代理；实例方法先实例化 {@code C} 再绑定；</li>
 *   <li>{@code a.b.C::<init>} —— 用无参构造器构造；</li>
 *   <li>{@code a.b.C::FIELD} —— 静态字段，其值必须可赋给目标接口。</li>
 * </ul>
 * 方法/字段代理只对<b>接口</b>成立（{@code MethodHandleProxies.asInterfaceInstance} 的限制），
 * 与 Fabric 一致。
 *
 * <p>实例按 {@code (模组 id, entrypoint key, 目标字符串, 接口名)} 缓存，
 * 与 {@code EntrypointStorage.NewEntry} "每个 type 只建一次"的语义一致：
 * 同一个模组的 {@code main} 入口点被重复调用时拿到的是同一个对象。
 *
 * <h2>错误语义</h2>
 * 解析失败一律抛 {@link FabricEntrypointException}，由 {@link FabricCompatRuntime} 逐模组捕获。
 * 本类自己绝不吞掉异常，也不做"尽力而为"的降级（例如不会因为找不到接口就跳过该模组）。
 */
final class FabricEntrypointResolver {

    /** 解析失败的显式异常类型；不继承 RuntimeException，强制调用方写 catch。 */
    static final class FabricEntrypointException extends Exception {
        private static final long serialVersionUID = 1L;

        FabricEntrypointException(String message) {
            super(message);
        }

        FabricEntrypointException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 解析结果：一个实现了目标接口的对象，以及要在它上面调用的接口方法。 */
    record Resolved(Object instance, Method method, Class<?> interfaceType) {
        Resolved {
            Objects.requireNonNull(instance, "instance");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(interfaceType, "interfaceType");
        }
    }

    private final ClassLoader loader;
    private final Map<String, Class<?>> interfaces = new ConcurrentHashMap<>();
    private final Map<String, Object> instances = new ConcurrentHashMap<>();
    private final Map<String, Method> methods = new ConcurrentHashMap<>();

    FabricEntrypointResolver(ClassLoader loader) {
        this.loader = Objects.requireNonNull(loader, "loader");
    }

    /**
     * 解析并（必要时）实例化一个入口点。
     *
     * @throws FabricEntrypointException 接口缺失、类缺失、类型不匹配、成员歧义、构造失败……
     */
    Resolved resolve(FabricModHandle mod, FabricEntrypointKind kind, String target)
            throws FabricEntrypointException {
        Objects.requireNonNull(mod, "mod");
        Objects.requireNonNull(kind, "kind");
        if (target == null || target.isBlank()) {
            throw new FabricEntrypointException("入口点目标为空（模组 " + mod.id()
                    + "，key " + kind.entrypointKey() + "）");
        }

        Class<?> interfaceType = interfaceOf(kind);
        if (!interfaceType.isInterface()) {
            throw new FabricEntrypointException("入口点接口 " + interfaceType.getName()
                    + " 不是接口，无法代理（模组 " + mod.id() + "）");
        }

        String cacheKey = cacheKey(mod.id(), kind, target, interfaceType.getName());
        Object instance = instances.get(cacheKey);
        if (instance == null) {
            instance = create(interfaceType, target, mod, kind);
            Object previous = instances.putIfAbsent(cacheKey, instance);
            if (previous != null) {
                instance = previous;
            }
        }
        if (!interfaceType.isInstance(instance)) {
            throw new FabricEntrypointException("入口点对象 " + instance.getClass().getName()
                    + " 不是 " + interfaceType.getName() + " 的实例（模组 " + mod.id()
                    + "，目标 " + target + "）");
        }
        Method method = methods.computeIfAbsent(interfaceType.getName() + "#" + kind.methodName(),
                key -> {
                    try {
                        return interfaceType.getMethod(kind.methodName());
                    } catch (NoSuchMethodException e) {
                        throw new IllegalStateException("入口点接口 " + interfaceType.getName()
                                + " 没有声明 " + kind.methodName() + "()，shim 与运行时契约不一致", e);
                    }
                });
        return new Resolved(instance, method, interfaceType);
    }

    private Class<?> interfaceOf(FabricEntrypointKind kind) throws FabricEntrypointException {
        String cacheKey = kind.name();
        Class<?> cached = interfaces.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        ClassNotFoundException last = null;
        for (String candidate : kind.interfaceCandidates()) {
            try {
                Class<?> found = Class.forName(candidate, false, loader);
                interfaces.put(cacheKey, found);
                return found;
            } catch (ClassNotFoundException e) {
                last = e;
            }
        }
        throw new FabricEntrypointException("找不到 " + kind.entrypointKey()
                + " 入口点接口，候选=" + kind.interfaceCandidates()
                + "（Fabric API shim 未提供该接口，或类加载器父链里没有它）", last);
    }

    private Object create(Class<?> interfaceType, String target, FabricModHandle mod,
                          FabricEntrypointKind kind) throws FabricEntrypointException {
        String where = "模组 " + mod.id() + " 的 " + kind.entrypointKey() + " 入口点 \"" + target + "\"";
        String[] parts = target.split("::", -1);
        if (parts.length >= 3) {
            throw new FabricEntrypointException(where + " 格式非法（最多一个 \"::\"）");
        }
        String className = parts[0].trim();
        if (className.isEmpty()) {
            throw new FabricEntrypointException(where + " 的类名为空");
        }

        Class<?> type;
        try {
            type = Class.forName(className, true, loader);
        } catch (ClassNotFoundException e) {
            throw new FabricEntrypointException(where + " 的类不存在：" + className
                    + "（该模组根是否真的进了 Fabric 类加载器？）", e);
        } catch (LinkageError e) {
            // 覆盖 NoClassDefFoundError、UnsupportedClassVersionError，以及静态初始化块抛异常时
            // Class.forName 包装出来的 ExceptionInInitializerError（LinkageError 的子类）。
            throw new FabricEntrypointException(where + " 的类加载/初始化失败：" + className
                    + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }

        if (parts.length == 1) {
            if (!interfaceType.isAssignableFrom(type)) {
                throw new FabricEntrypointException("类 " + type.getName() + " 不能赋给 "
                        + interfaceType.getName() + "（" + where + "）");
            }
            return instantiate(type, where);
        }

        String member = parts[1].trim();
        if (member.isEmpty()) {
            throw new FabricEntrypointException(where + " 的 \"::\" 之后为空");
        }

        List<Executable> executables = new ArrayList<>();
        for (Method candidate : type.getDeclaredMethods()) {
            if (candidate.getName().equals(member)) {
                executables.add(candidate);
            }
        }
        if (executables.isEmpty()) {
            // Kotlin `internal` members are mangled as `name$module`. Fabric's Class::member form has
            // to resolve them too: measured on skyblock-api, whose entrypoint is `SkyBlockAPI::postInit`
            // while the actual method is `postInit$tech_thatgravyboat_skyblock_api`. Matching by the
            // mangled prefix is shape-based, not mod-specific.
            for (Method candidate : type.getDeclaredMethods()) {
                if (candidate.getName().startsWith(member + "$")) {
                    executables.add(candidate);
                }
            }
        }
        if (executables.size() > 1) {
            throw new FabricEntrypointException("在 " + type.getName() + " 上找到多个 " + member
                    + "，歧义（" + where + "）");
        }
        if (member.equals("<init>")) {
            executables.addAll(Arrays.asList(type.getDeclaredConstructors()));
        }

        Field field = null;
        try {
            field = type.getDeclaredField(member);
        } catch (NoSuchFieldException ignored) {
            // 不是字段，正常。
        }
        if (field != null) {
            if (!Modifier.isStatic(field.getModifiers())) {
                throw new FabricEntrypointException("字段 " + where + " 必须是 static");
            }
            if (!executables.isEmpty()) {
                throw new FabricEntrypointException(where + " 同时指向字段与方法，歧义");
            }
            if (!interfaceType.isAssignableFrom(field.getType())) {
                throw new FabricEntrypointException("字段 " + where + " 的类型 " + field.getType().getName()
                        + " 不能赋给 " + interfaceType.getName());
            }
            try {
                field.setAccessible(true);
                return field.get(null);
            } catch (IllegalAccessException e) {
                throw new FabricEntrypointException("字段 " + where + " 不可访问", e);
            }
        }

        if (!interfaceType.isInterface()) {
            throw new FabricEntrypointException("不能把 " + where
                    + " 代理到非接口类型 " + interfaceType.getName());
        }
        if (executables.isEmpty()) {
            throw new FabricEntrypointException("在 " + type.getName() + " 上找不到 " + member
                    + "（" + where + "）");
        }
        if (executables.size() > 1) {
            throw new FabricEntrypointException("在 " + type.getName() + " 上找到多个 " + member
                    + "，歧义（" + where + "）");
        }

        Executable executable = executables.get(0);
        Object receiver = null;
        MethodHandle handle;
        try {
            if (executable instanceof Method method) {
                if (!Modifier.isStatic(method.getModifiers())) {
                    receiver = instantiate(type, where);
                }
                method.setAccessible(true);
                handle = MethodHandles.lookup().unreflect(method);
            } else {
                handle = MethodHandles.lookup().unreflectConstructor((Constructor<?>) executable);
            }
        } catch (IllegalAccessException e) {
            throw new FabricEntrypointException("无法取用 " + where + " 的方法句柄", e);
        }
        if (receiver != null) {
            handle = handle.bindTo(receiver);
        }
        try {
            return MethodHandleProxies.asInterfaceInstance(interfaceType, handle);
        } catch (RuntimeException e) {
            throw new FabricEntrypointException("无法为 " + where + " 建立 " + interfaceType.getName()
                    + " 代理: " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    private Object instantiate(Class<?> type, String where) throws FabricEntrypointException {
        if (type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
            throw new FabricEntrypointException("类 " + type.getName() + " 是接口或抽象类，无法实例化（"
                    + where + "）");
        }
        try {
            Constructor<?> constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (NoSuchMethodException e) {
            throw new FabricEntrypointException("类 " + type.getName()
                    + " 没有无参构造器，无法实例化（" + where + "）", e);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new FabricEntrypointException("实例化 " + type.getName() + " 失败（" + where + "）: "
                    + cause.getClass().getName() + ": " + cause.getMessage(), cause);
        }
    }

    private static String cacheKey(String modId, FabricEntrypointKind kind, String target,
                                   String interfaceName) {
        return modId + '\u0000' + kind.entrypointKey() + '\u0000' + target + '\u0000' + interfaceName;
    }
}
