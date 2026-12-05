package com.sans.patchloader;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile;
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Patches a dex file the LibLoader way: adds a {@code <clinit>} to
 * {@code Lcom/unity3d/player/UnityPlayerActivity;} that calls a static
 * {@code __libloader_init()V}, which calls
 * {@code System.loadLibrary("<libName>")} inside a try/catch for
 * {@code UnsatisfiedLinkError} (so a load failure can never crash the
 * game at launch — the documented deviation from LibLoader in our
 * GSMods/DeepSeek/Timescale builds).
 *
 * This is the exact smali shape from the proven builds:
 * <pre>
 * .method static constructor &lt;clinit&gt;()V
 *     invoke-static {}, ...UnityPlayerActivity;-&gt;__libloader_init()V
 *     return-void
 * .end method
 *
 * .method static __libloader_init()V
 *     :try_start_0
 *     const-string v0, "&lt;libName&gt;"
 *     invoke-static {v0}, Ljava/lang/System;-&gt;loadLibrary(Ljava/lang/String;)V
 *     :try_end_0
 *     .catch Ljava/lang/UnsatisfiedLinkError; {:try_start_0 .. :try_end_0} :catch_0
 *     return-void
 *     :catch_0
 *     return-void
 * .end method
 * </pre>
 *
 * Implementation note: the patch is built as an {@link ImmutableDexFile}
 * (every class deep-copied to immutable form, the target class rebuilt
 * with the two extra methods) and written with
 * {@link DexFileFactory#writeDexFile}, whose DexPool writer interns all
 * references itself. Building the same thing on a {@code DexBuilder}
 * does NOT work — the builder's pools demand builder-interned
 * references inside method bodies, which copied implementations do not
 * have.
 *
 * If {@code <clinit>} already exists, the call is prepended to it — but
 * only when it has no try blocks and no debug items (prepending shifts
 * code addresses, which would need try/debug address fixups). A complex
 * existing {@code <clinit>} is refused with a clear error instead of a
 * risky rewrite. In practice Unity's UnityPlayerActivity has no
 * {@code <clinit>} at all.
 */
public final class DexPatch {

    public static final String TARGET_CLASS = "Lcom/unity3d/player/UnityPlayerActivity;";
    public static final String INIT_METHOD = "__libloader_init";
    private static final String LOAD_LIBRARY_HOLDER = "Ljava/lang/System;";
    private static final String UNSATISFIED_LINK_ERROR = "Ljava/lang/UnsatisfiedLinkError;";

    private DexPatch() {
    }

    public static final class PatchFailedException extends Exception {
        public PatchFailedException(String message) {
            super(message);
        }
    }

    /** True if this dex contains UnityPlayerActivity. */
    public static boolean containsTarget(byte[] dexBytes) throws Exception {
        Opcodes opcodes = opcodesFor(dexBytes);
        DexBackedDexFile dex = new DexBackedDexFile(opcodes, dexBytes, 0);
        return findTarget(dex) != null;
    }

    /**
     * Returns the patched dex bytes, or null if this dex does not contain
     * UnityPlayerActivity (the caller tries the next dex in a multidex APK).
     */
    public static byte[] patch(byte[] dexBytes, String libName) throws Exception {
        Opcodes opcodes = opcodesFor(dexBytes);
        DexBackedDexFile dex = new DexBackedDexFile(opcodes, dexBytes, 0);
        ClassDef target = findTarget(dex);
        if (target == null) return null;

        List<ClassDef> newClasses = new ArrayList<>();
        for (ClassDef classDef : dex.getClasses()) {
            if (classDef.getType().equals(TARGET_CLASS)) {
                newClasses.add(buildPatchedClass(classDef, libName));
            } else {
                newClasses.add(ImmutableClassDef.of(classDef));
            }
        }
        ImmutableDexFile patched = new ImmutableDexFile(opcodes, newClasses);

        File tmp = File.createTempFile("patched-", ".dex");
        try {
            DexFileFactory.writeDexFile(tmp.getAbsolutePath(), patched);
            byte[] out = java.nio.file.Files.readAllBytes(tmp.toPath());
            verifyPatched(out, libName);
            return out;
        } finally {
            tmp.delete();
        }
    }

    private static ClassDef findTarget(DexFile dex) {
        for (ClassDef classDef : dex.getClasses()) {
            if (TARGET_CLASS.equals(classDef.getType())) return classDef;
        }
        return null;
    }

    private static Opcodes opcodesFor(byte[] dexBytes) throws PatchFailedException {
        if (dexBytes.length < 8 || dexBytes[0] != 'd' || dexBytes[1] != 'e'
                || dexBytes[2] != 'x' || dexBytes[3] != '\n') {
            throw new PatchFailedException("not a dex file (bad magic)");
        }
        String version = new String(dexBytes, 4, 3, StandardCharsets.US_ASCII);
        int api;
        switch (version) {
            case "035": api = 21; break;
            case "037": api = 26; break;
            case "038": api = 28; break;
            case "039": api = 33; break;
            case "040": api = 34; break;
            default:
                throw new PatchFailedException("unsupported dex version: " + version);
        }
        return Opcodes.forApi(api);
    }

    private static ClassDef buildPatchedClass(ClassDef classDef, String libName)
            throws PatchFailedException {
        List<Method> methods = new ArrayList<>();
        boolean hadClinit = false;
        for (Method m : classDef.getDirectMethods()) {
            if ("<clinit>".equals(m.getName())) {
                hadClinit = true;
                methods.add(prependInitCall(m));
            } else {
                methods.add(ImmutableMethod.of(m));
            }
        }
        for (Method m : classDef.getVirtualMethods()) {
            methods.add(ImmutableMethod.of(m));
        }
        if (!hadClinit) {
            methods.add(buildClinit(libName));
        }
        methods.add(buildInitMethod(libName));
        return new ImmutableClassDef(
                classDef.getType(),
                classDef.getAccessFlags(),
                classDef.getSuperclass(),
                classDef.getInterfaces(),
                classDef.getSourceFile(),
                classDef.getAnnotations(),
                classDef.getFields(),
                methods);
    }

    /**
     * Prepends the {@code __libloader_init()} call to an existing
     * {@code <clinit>}. The prepended invoke is 3 code units, so every
     * absolute address in the original body shifts by 3 — try blocks are
     * shifted, debug items are refused (they would need rebuilding).
     */
    private static Method prependInitCall(Method clinit) throws PatchFailedException {
        MethodImplementation impl = clinit.getImplementation();
        if (impl == null) {
            return buildClinit(null);
        }
        if (impl.getDebugItems().iterator().hasNext()) {
            throw new PatchFailedException(
                    "existing <clinit> has debug info — refusing to rewrite it");
        }
        List<Instruction> instructions = new ArrayList<>();
        instructions.add(new ImmutableInstruction35c(
                Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
                new ImmutableMethodReference(TARGET_CLASS, INIT_METHOD,
                        Collections.emptyList(), "V")));
        for (Instruction insn : impl.getInstructions()) {
            instructions.add(ImmutableInstruction.of(insn));
        }
        List<ImmutableTryBlock> tryBlocks = new ArrayList<>();
        for (com.android.tools.smali.dexlib2.iface.TryBlock<? extends
                com.android.tools.smali.dexlib2.iface.ExceptionHandler> tb
                : impl.getTryBlocks()) {
            List<ImmutableExceptionHandler> handlers = new ArrayList<>();
            for (com.android.tools.smali.dexlib2.iface.ExceptionHandler h
                    : tb.getExceptionHandlers()) {
                handlers.add(new ImmutableExceptionHandler(
                        h.getExceptionType(), h.getHandlerCodeAddress() + 3));
            }
            tryBlocks.add(new ImmutableTryBlock(
                    tb.getStartCodeAddress() + 3, tb.getCodeUnitCount(), handlers));
        }
        ImmutableMethodImplementation newImpl = new ImmutableMethodImplementation(
                impl.getRegisterCount(), instructions, tryBlocks,
                Collections.emptyList());
        return new ImmutableMethod(
                clinit.getDefiningClass(), clinit.getName(), clinit.getParameters(),
                clinit.getReturnType(), clinit.getAccessFlags(),
                clinit.getAnnotations(), clinit.getHiddenApiRestrictions(), newImpl);
    }

    private static Method buildClinit(String libName) {
        List<Instruction> instructions = new ArrayList<>();
        instructions.add(new ImmutableInstruction35c(
                Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
                new ImmutableMethodReference(TARGET_CLASS, INIT_METHOD,
                        Collections.emptyList(), "V")));
        instructions.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
        ImmutableMethodImplementation impl = new ImmutableMethodImplementation(
                0, instructions, Collections.emptyList(), Collections.emptyList());
        int flags = AccessFlags.STATIC.getValue() | AccessFlags.CONSTRUCTOR.getValue();
        return new ImmutableMethod(
                TARGET_CLASS, "<clinit>", Collections.emptyList(), "V",
                flags, Collections.emptySet(), Collections.emptySet(), impl);
    }

    private static Method buildInitMethod(String libName) {
        // Code layout (code units):
        //   0: const-string v0, libName            (21c, 2 units)
        //   2: invoke-static {v0}, System.loadLibrary (35c, 3 units)
        //   5: return-void                          (10x, 1 unit)
        //   6: return-void  (catch handler)
        // Try block covers 0..5 (const-string + invoke), handler at 6.
        List<Instruction> instructions = new ArrayList<>();
        instructions.add(new ImmutableInstruction21c(
                Opcode.CONST_STRING, 0, new ImmutableStringReference(libName)));
        instructions.add(new ImmutableInstruction35c(
                Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0,
                new ImmutableMethodReference(LOAD_LIBRARY_HOLDER, "loadLibrary",
                        Collections.singletonList("Ljava/lang/String;"), "V")));
        instructions.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
        instructions.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
        List<ImmutableTryBlock> tryBlocks = Collections.singletonList(
                new ImmutableTryBlock(0, 5, Collections.singletonList(
                        new ImmutableExceptionHandler(UNSATISFIED_LINK_ERROR, 6))));
        ImmutableMethodImplementation impl = new ImmutableMethodImplementation(
                1, instructions, tryBlocks, Collections.emptyList());
        return new ImmutableMethod(
                TARGET_CLASS, INIT_METHOD, Collections.emptyList(), "V",
                AccessFlags.STATIC.getValue(),
                Collections.emptySet(), Collections.emptySet(), impl);
    }

    /** Reloads the written dex and asserts the two methods are really there. */
    private static void verifyPatched(byte[] dexBytes, String libName) throws Exception {
        Opcodes opcodes = opcodesFor(dexBytes);
        DexBackedDexFile dex = new DexBackedDexFile(opcodes, dexBytes, 0);
        ClassDef target = findTarget(dex);
        if (target == null) {
            throw new PatchFailedException("self-check failed: target class vanished");
        }
        boolean sawClinit = false;
        boolean sawInit = false;
        for (Method m : target.getDirectMethods()) {
            if ("<clinit>".equals(m.getName())) {
                sawClinit = true;
                assertCallsInit(m);
            } else if (INIT_METHOD.equals(m.getName())) {
                sawInit = true;
                assertInitBody(m);
            }
        }
        if (!sawClinit || !sawInit) {
            throw new PatchFailedException(
                    "self-check failed: clinit=" + sawClinit + " init=" + sawInit);
        }
    }

    private static void assertCallsInit(Method clinit) throws PatchFailedException {
        MethodImplementation impl = clinit.getImplementation();
        if (impl == null) throw new PatchFailedException("self-check: <clinit> has no code");
        for (Instruction insn : impl.getInstructions()) {
            if (insn.getOpcode() == Opcode.INVOKE_STATIC
                    && insn instanceof com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c) {
                com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c i =
                        (com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c) insn;
                if (i.getReference() instanceof com.android.tools.smali.dexlib2.iface.reference.MethodReference) {
                    com.android.tools.smali.dexlib2.iface.reference.MethodReference ref =
                            (com.android.tools.smali.dexlib2.iface.reference.MethodReference) i.getReference();
                    if (INIT_METHOD.equals(ref.getName())) return;
                }
            }
        }
        throw new PatchFailedException("self-check: <clinit> does not call " + INIT_METHOD);
    }

    private static void assertInitBody(Method init) throws PatchFailedException {
        MethodImplementation impl = init.getImplementation();
        if (impl == null) throw new PatchFailedException("self-check: init has no code");
        boolean sawString = false;
        boolean sawLoad = false;
        for (Instruction insn : impl.getInstructions()) {
            if (insn.getOpcode() == Opcode.CONST_STRING) sawString = true;
            if (insn.getOpcode() == Opcode.INVOKE_STATIC) sawLoad = true;
        }
        if (!sawString || !sawLoad || impl.getTryBlocks().isEmpty()) {
            throw new PatchFailedException("self-check: init body is wrong");
        }
    }
}
