package com.laikaxvi.atmosphere.mc.jvm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.laikaxvi.atmosphere.mc.player.AtmospherePlayerEntity;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Full reflective and dynamic Java 21 execution bridge into the live Minecraft JVM container,
 * Fabric Loader, registries, worlds, entities, and modpack classes.
 */
public final class JvmContainerBridge {

    private static final int MAX_HANDLES = 256;
    private final AtomicInteger handleSeq = new AtomicInteger(1);
    private final AtomicInteger evalSeq = new AtomicInteger(1);
    private final Map<String, Object> handles = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
            return size() > MAX_HANDLES;
        }
    };
    private final Map<String, Object> persistentBindings = new ConcurrentHashMap<>();

    public synchronized String storeHandle(Object obj) {
        if (obj == null) return "null";
        String key = "$obj_" + handleSeq.getAndIncrement();
        handles.put(key, obj);
        return key;
    }

    public synchronized Object resolveHandle(String key, MinecraftServer server, AtmospherePlayerEntity self) {
        if (key == null) return null;
        return switch (key.trim()) {
            case "$server", "server" -> server;
            case "$self", "$player", "self" -> self;
            case "$level", "$world", "level" -> self != null ? self.serverLevel() : (server != null ? server.overworld() : null);
            case "$playerList", "playerList" -> server != null ? server.getPlayerList() : null;
            case "$recipeManager", "recipeManager" -> server != null ? server.getRecipeManager() : null;
            case "$fabricLoader", "fabricLoader" -> FabricLoader.getInstance();
            case "$bindings", "bindings" -> persistentBindings;
            default -> handles.get(key.trim());
        };
    }

    private <T> T runOnServerOrHere(MinecraftServer server, Supplier<T> task) throws Exception {
        if (server == null || server.isSameThread()) {
            return task.get();
        }
        CompletableFuture<T> fut = new CompletableFuture<>();
        server.execute(() -> {
            try {
                fut.complete(task.get());
            } catch (Throwable t) {
                fut.completeExceptionally(t);
            }
        });
        return fut.get(15, TimeUnit.SECONDS);
    }

    public String inspectContainer(MinecraftServer server, AtmospherePlayerEntity self) {
        StringBuilder sb = new StringBuilder();
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long maxMb = rt.maxMemory() / (1024 * 1024);

        sb.append("=== Minecraft Java Container ===\n");
        sb.append("Java: ").append(System.getProperty("java.version"))
                .append(" (").append(System.getProperty("java.vm.name")).append(")\n");
        sb.append("Compiler (javax.tools): ").append(ToolProvider.getSystemJavaCompiler() != null ? "AVAILABLE" : "JRE-only (use jvm_access_member reflection)").append('\n');
        sb.append(String.format(Locale.US, "Heap: %d MB used / %d MB max | Threads: %d | Processors: %d\n",
                usedMb, maxMb, Thread.activeCount(), rt.availableProcessors()));

        try {
            FabricLoader loader = FabricLoader.getInstance();
            sb.append("Environment: ").append(loader.getEnvironmentType())
                    .append(" | GameDir: ").append(loader.getGameDir()).append('\n');
            List<String> mods = new ArrayList<>();
            for (ModContainer mc : loader.getAllMods()) {
                String id = mc.getMetadata().getId();
                if (!id.startsWith("fabric-") || id.equals("fabric-api")) {
                    mods.add(id + "@" + mc.getMetadata().getVersion().getFriendlyString());
                }
            }
            sb.append("Loaded Mods (").append(loader.getAllMods().size()).append(" total): ")
                    .append(String.join(", ", mods.subList(0, Math.min(35, mods.size())))).append('\n');
        } catch (Throwable ignored) {
            sb.append("FabricLoader: (not initialized in pure unit-test JVM)\n");
        }

        try {
            sb.append(String.format(Locale.US,
                    "Registries: blocks=%d, items=%d, entities=%d, blockEntities=%d, statusEffects=%d\n",
                    BuiltInRegistries.BLOCK.size(),
                    BuiltInRegistries.ITEM.size(),
                    BuiltInRegistries.ENTITY_TYPE.size(),
                    BuiltInRegistries.BLOCK_ENTITY_TYPE.size(),
                    BuiltInRegistries.MOB_EFFECT.size()));
        } catch (Throwable ignored) {}

        if (server != null) {
            List<String> dims = new ArrayList<>();
            for (ServerLevel lvl : server.getAllLevels()) {
                dims.add(lvl.dimension().location() + " (players=" + lvl.players().size() + ")");
            }
            sb.append("Loaded Dimensions: ").append(String.join(", ", dims)).append('\n');
        }
        sb.append("Live Root Handles: $server, $self ($player), $level ($world), $playerList, $recipeManager, $fabricLoader, $bindings");
        synchronized (this) {
            if (!handles.isEmpty()) {
                sb.append(" | Stored handles: ").append(String.join(", ", handles.keySet()));
            }
        }
        return sb.toString();
    }

    public String inspectClass(String className, String filter) {
        if (className == null || className.isBlank()) return "Missing className.";
        try {
            Class<?> cls = loadClassFlexible(className.trim());
            String q = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
            StringBuilder sb = new StringBuilder();
            sb.append("Class: ").append(cls.getName()).append('\n');
            if (cls.getSuperclass() != null) {
                sb.append("Superclass: ").append(cls.getSuperclass().getName()).append('\n');
            }
            Class<?>[] ifaces = cls.getInterfaces();
            if (ifaces.length > 0) {
                sb.append("Interfaces: ").append(Arrays.stream(ifaces).map(Class::getName).reduce((a, b) -> a + ", " + b).orElse("")).append('\n');
            }

            sb.append("\nFields:\n");
            int fShown = 0;
            for (Field f : getAllFields(cls)) {
                String sig = Modifier.toString(f.getModifiers()) + " " + f.getType().getSimpleName() + " " + f.getName();
                if (q.isEmpty() || sig.toLowerCase(Locale.ROOT).contains(q)) {
                    sb.append("  ").append(sig.trim()).append('\n');
                    if (++fShown >= 45) {
                        sb.append("  … (use 'filter' to narrow fields)\n");
                        break;
                    }
                }
            }

            sb.append("\nConstructors:\n");
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                sb.append("  ").append(cls.getSimpleName()).append('(')
                        .append(formatParams(c.getParameterTypes())).append(")\n");
            }

            sb.append("\nMethods:\n");
            int mShown = 0;
            for (Method m : cls.getMethods()) {
                if (m.getDeclaringClass() == Object.class) continue;
                String sig = Modifier.toString(m.getModifiers() & ~Modifier.ABSTRACT) + " "
                        + m.getReturnType().getSimpleName() + " " + m.getName() + "(" + formatParams(m.getParameterTypes()) + ")";
                if (q.isEmpty() || sig.toLowerCase(Locale.ROOT).contains(q)) {
                    sb.append("  ").append(sig.trim()).append('\n');
                    if (++mShown >= 65) {
                        sb.append("  … (use 'filter' to narrow methods)\n");
                        break;
                    }
                }
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "Class lookup error for '" + className + "': " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    public String accessMember(
            MinecraftServer server,
            AtmospherePlayerEntity self,
            String targetSpec,
            String memberName,
            String action,
            JsonArray argsJson
    ) {
        if (targetSpec == null || targetSpec.isBlank()) return "Missing 'target' ($server, $self, $level, $obj_N, or fully-qualified class name).";
        try {
            return runOnServerOrHere(server, () -> {
                try {
                    Object instance = resolveHandle(targetSpec, server, self);
                    Class<?> cls = instance != null ? instance.getClass() : loadClassFlexible(targetSpec.trim());
                    String act = (action == null || action.isBlank()) ? "invoke" : action.trim().toLowerCase(Locale.ROOT);

                    if ("new".equals(act) || "construct".equals(act)) {
                        Object created = invokeConstructor(cls, argsJson, server, self);
                        return formatReturnValue("new " + cls.getSimpleName(), created);
                    }
                    if (memberName == null || memberName.isBlank()) {
                        return "Missing 'member' field or method name.";
                    }
                    if ("get_field".equals(act) || "field".equals(act)) {
                        Field f = findField(cls, memberName.trim());
                        f.setAccessible(true);
                        Object val = f.get(Modifier.isStatic(f.getModifiers()) ? null : instance);
                        return formatReturnValue(cls.getSimpleName() + "." + f.getName(), val);
                    }
                    if ("set_field".equals(act)) {
                        if (argsJson == null || argsJson.isEmpty()) return "set_field requires 1 value in 'args'.";
                        Field f = findField(cls, memberName.trim());
                        f.setAccessible(true);
                        Object coerced = coerceArg(argsJson.get(0), f.getType(), server, self);
                        f.set(Modifier.isStatic(f.getModifiers()) ? null : instance, coerced);
                        return "Updated field " + cls.getSimpleName() + "." + f.getName() + " = " + coerced;
                    }

                    // Method invocation
                    Object res = invokeMethod(cls, instance, memberName.trim(), argsJson, server, self);
                    return formatReturnValue(cls.getSimpleName() + "." + memberName.trim() + "()", res);
                } catch (Throwable t) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    return "Reflection error: " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
                }
            });
        } catch (Exception e) {
            return "Container access error: " + e.getMessage();
        }
    }

    /**
     * Compiles and executes live Java 21 code directly inside the running Minecraft JVM container,
     * providing `MinecraftServer server`, `ServerPlayer self`, `ServerLevel level`, and `Map<String, Object> bindings`.
     */
    public String evalJava(MinecraftServer server, AtmospherePlayerEntity self, String codeBody, String extraImports) {
        if (codeBody == null || codeBody.isBlank()) return "Missing Java 'code' body.";
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return "System JavaCompiler (javax.tools) is unavailable in this JRE; use jvm_inspect_class and jvm_access_member for reflective container operations.";
        }
        String className = "AtmosphereDynamicEval_" + evalSeq.getAndIncrement();
        String pkgName = "com.laikaxvi.atmosphere.mc.jvm.dyn";
        String fullClassName = pkgName + "." + className;

        StringBuilder src = new StringBuilder();
        src.append("package ").append(pkgName).append(";\n");
        src.append("import java.util.*;\n");
        src.append("import java.io.*;\n");
        src.append("import java.lang.reflect.*;\n");
        if (server != null) {
            src.append("import net.minecraft.server.MinecraftServer;\n");
            src.append("import net.minecraft.server.level.*;\n");
            src.append("import net.minecraft.core.*;\n");
            src.append("import net.minecraft.core.registries.*;\n");
            src.append("import net.minecraft.network.chat.*;\n");
            src.append("import net.minecraft.world.entity.*;\n");
            src.append("import net.minecraft.world.item.*;\n");
            src.append("import net.minecraft.world.level.*;\n");
            src.append("import net.minecraft.world.level.block.*;\n");
            src.append("import net.minecraft.world.phys.*;\n");
        }
        if (extraImports != null && !extraImports.isBlank()) {
            for (String imp : extraImports.split("[;\\n]")) {
                String t = imp.trim();
                if (!t.isEmpty()) {
                    if (!t.startsWith("import ")) src.append("import ");
                    src.append(t).append(";\n");
                }
            }
        }
        String srvType = server != null ? "MinecraftServer" : "Object";
        String selfType = server != null ? "ServerPlayer" : "Object";
        String lvlType = server != null ? "ServerLevel" : "Object";
        src.append("public final class ").append(className).append(" {\n");
        src.append("  public static Object execute(").append(srvType).append(" server, ")
                .append(selfType).append(" self, ").append(lvlType).append(" level, Map<String, Object> bindings) throws Exception {\n");
        String trimmedBody = codeBody.trim();
        if (!trimmedBody.contains("return ") && !trimmedBody.endsWith(";") && !trimmedBody.endsWith("}")) {
            src.append("    return (").append(trimmedBody).append(");\n");
        } else {
            src.append("    ").append(trimmedBody).append("\n");
            if (!trimmedBody.contains("return ")) {
                src.append("    return \"ok\";\n");
            }
        }
        src.append("  }\n}\n");

        try {
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            StandardJavaFileManager stdFm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null);
            InMemoryFileManager memFm = new InMemoryFileManager(stdFm, JvmContainerBridge.class.getClassLoader());
            JavaFileObject sourceObj = new StringJavaSource(fullClassName, src.toString());

            List<String> options = List.of("-classpath", buildCompilationClasspath(), "--release", "21");
            Boolean ok = compiler.getTask(null, memFm, diagnostics, options, null, List.of(sourceObj)).call();
            if (!Boolean.TRUE.equals(ok)) {
                StringBuilder err = new StringBuilder("Java compilation error:\n");
                for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                    err.append("Line ").append(d.getLineNumber()).append(": ").append(d.getMessage(Locale.ROOT)).append('\n');
                }
                return err.toString().trim();
            }

            Class<?> compiled = memFm.getClassLoader(null).loadClass(fullClassName);
            Method execMethod = compiled.getMethod("execute",
                    server != null ? MinecraftServer.class : Object.class,
                    server != null ? ServerPlayer.class : Object.class,
                    server != null ? ServerLevel.class : Object.class,
                    Map.class);

            return runOnServerOrHere(server, () -> {
                try {
                    ServerLevel lvl = self != null ? self.serverLevel() : (server != null ? server.overworld() : null);
                    Object out = execMethod.invoke(null, server, self, lvl, persistentBindings);
                    return formatReturnValue("evalJava", out);
                } catch (Throwable t) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    return "Java runtime exception: " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
                }
            });
        } catch (Throwable t) {
            return "evalJava error: " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private String buildCompilationClasspath() {
        Set<String> paths = new LinkedHashSet<>();
        String sysCp = System.getProperty("java.class.path", "");
        if (!sysCp.isBlank()) {
            paths.addAll(Arrays.asList(sysCp.split(File.pathSeparator)));
        }
        ClassLoader cl = JvmContainerBridge.class.getClassLoader();
        while (cl != null) {
            if (cl instanceof URLClassLoader ucl) {
                for (URL u : ucl.getURLs()) {
                    try {
                        if ("file".equalsIgnoreCase(u.getProtocol())) {
                            paths.add(new File(u.toURI()).getAbsolutePath());
                        }
                    } catch (Exception ignored) {}
                }
            }
            // Fabric KnotClassLoader exposes getURLs() / delegate URLs reflectively
            try {
                Method getUrls = cl.getClass().getDeclaredMethod("getURLs");
                getUrls.setAccessible(true);
                Object res = getUrls.invoke(cl);
                if (res instanceof URL[] arr) {
                    for (URL u : arr) {
                        if ("file".equalsIgnoreCase(u.getProtocol())) {
                            paths.add(new File(u.toURI()).getAbsolutePath());
                        }
                    }
                }
            } catch (Throwable ignored) {}
            cl = cl.getParent();
        }
        return String.join(File.pathSeparator, paths);
    }

    private String formatReturnValue(String label, Object val) {
        if (val == null) return label + " -> null";
        if (val instanceof Number || val instanceof Boolean || val instanceof String || val instanceof Character || val instanceof Enum<?>) {
            return label + " -> " + val;
        }
        String handle = storeHandle(val);
        String preview;
        try {
            preview = String.valueOf(val);
            if (preview.length() > 600) preview = preview.substring(0, 600) + "…";
        } catch (Throwable t) {
            preview = val.getClass().getName();
        }
        return label + " -> [" + handle + " : " + val.getClass().getName() + "] " + preview;
    }

    private Class<?> loadClassFlexible(String name) throws ClassNotFoundException {
        return switch (name) {
            case "int" -> int.class;
            case "long" -> long.class;
            case "double" -> double.class;
            case "float" -> float.class;
            case "boolean" -> boolean.class;
            case "String" -> String.class;
            default -> Class.forName(name, false, JvmContainerBridge.class.getClassLoader());
        };
    }

    private static List<Field> getAllFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            out.addAll(Arrays.asList(cur.getDeclaredFields()));
            cur = cur.getSuperclass();
        }
        return out;
    }

    private static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        Class<?> cur = cls;
        while (cur != null) {
            for (Field f : cur.getDeclaredFields()) {
                if (f.getName().equals(name)) return f;
            }
            cur = cur.getSuperclass();
        }
        throw new NoSuchFieldException(name + " on " + cls.getName());
    }

    private Object invokeConstructor(Class<?> cls, JsonArray argsJson, MinecraftServer server, AtmospherePlayerEntity self) throws Exception {
        int arity = argsJson == null ? 0 : argsJson.size();
        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            if (c.getParameterCount() == arity) {
                Object[] coerced = coerceArgs(argsJson, c.getParameterTypes(), server, self);
                if (coerced != null) {
                    c.setAccessible(true);
                    return c.newInstance(coerced);
                }
            }
        }
        throw new NoSuchMethodException("No matching constructor on " + cls.getName() + " for arity " + arity);
    }

    private Object invokeMethod(Class<?> cls, Object instance, String name, JsonArray argsJson, MinecraftServer server, AtmospherePlayerEntity self) throws Exception {
        int arity = argsJson == null ? 0 : argsJson.size();
        List<Method> candidates = new ArrayList<>();
        candidates.addAll(Arrays.asList(cls.getMethods()));
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!candidates.contains(m)) candidates.add(m);
            }
            cur = cur.getSuperclass();
        }
        for (Method m : candidates) {
            if (m.getName().equals(name) && m.getParameterCount() == arity) {
                Object[] coerced = coerceArgs(argsJson, m.getParameterTypes(), server, self);
                if (coerced != null) {
                    m.setAccessible(true);
                    Object target = Modifier.isStatic(m.getModifiers()) ? null : instance;
                    return m.invoke(target, coerced);
                }
            }
        }
        throw new NoSuchMethodException("No matching method " + name + " (arity " + arity + ") on " + cls.getName());
    }

    private Object[] coerceArgs(JsonArray argsJson, Class<?>[] paramTypes, MinecraftServer server, AtmospherePlayerEntity self) {
        if (paramTypes.length == 0) return new Object[0];
        Object[] out = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            try {
                out[i] = coerceArg(argsJson.get(i), paramTypes[i], server, self);
            } catch (Throwable t) {
                return null;
            }
        }
        return out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object coerceArg(JsonElement el, Class<?> targetType, MinecraftServer server, AtmospherePlayerEntity self) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            String s = el.getAsString();
            Object handleObj = resolveHandle(s, server, self);
            if (handleObj != null && targetType.isAssignableFrom(handleObj.getClass())) {
                return handleObj;
            }
            if (targetType == String.class || targetType == CharSequence.class || targetType == Object.class) return s;
            if (targetType.isEnum()) return Enum.valueOf((Class<Enum>) targetType, s.toUpperCase(Locale.ROOT));
        }
        if (targetType == int.class || targetType == Integer.class) return el.getAsInt();
        if (targetType == long.class || targetType == Long.class) return el.getAsLong();
        if (targetType == double.class || targetType == Double.class) return el.getAsDouble();
        if (targetType == float.class || targetType == Float.class) return el.getAsFloat();
        if (targetType == boolean.class || targetType == Boolean.class) return el.getAsBoolean();
        if (targetType == byte.class || targetType == Byte.class) return el.getAsByte();
        if (targetType == short.class || targetType == Short.class) return el.getAsShort();
        if (targetType == Object.class && el.isJsonPrimitive()) {
            var p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isNumber()) return p.getAsNumber();
            return p.getAsString();
        }
        throw new IllegalArgumentException("Cannot coerce " + el + " to " + targetType.getName());
    }

    private static String formatParams(Class<?>[] params) {
        if (params.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(params[i].getSimpleName());
        }
        return sb.toString();
    }

    private static final class StringJavaSource extends SimpleJavaFileObject {
        private final String code;

        StringJavaSource(String className, String code) {
            super(URI.create("string:///" + className.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }

    private static final class ByteArrayJavaClass extends SimpleJavaFileObject {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        ByteArrayJavaClass(String className) {
            super(URI.create("bytes:///" + className.replace('.', '/') + Kind.CLASS.extension), Kind.CLASS);
        }

        @Override
        public OutputStream openOutputStream() {
            return bytes;
        }

        byte[] getBytes() {
            return bytes.toByteArray();
        }
    }

    private static final class InMemoryFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private final Map<String, ByteArrayJavaClass> compiledClasses = new ConcurrentHashMap<>();
        private final ClassLoader parentLoader;

        InMemoryFileManager(StandardJavaFileManager fileManager, ClassLoader parentLoader) {
            super(fileManager);
            this.parentLoader = parentLoader;
        }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
            ByteArrayJavaClass out = new ByteArrayJavaClass(className);
            compiledClasses.put(className, out);
            return out;
        }

        @Override
        public ClassLoader getClassLoader(Location location) {
            return new ClassLoader(parentLoader) {
                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    ByteArrayJavaClass cls = compiledClasses.get(name);
                    if (cls != null) {
                        byte[] b = cls.getBytes();
                        return defineClass(name, b, 0, b.length);
                    }
                    return super.findClass(name);
                }
            };
        }
    }
}
