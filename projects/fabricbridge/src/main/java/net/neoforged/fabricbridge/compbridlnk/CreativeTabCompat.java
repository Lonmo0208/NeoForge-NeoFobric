package net.neoforged.fabricbridge.compbridlnk;

import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routes Fabric's creative-tab paging interface onto the page state the NeoForge screen keeps.
 *
 * <p>Fabric's creative tab paging API is implemented by a client mixin that adds its own page arrows
 * and its own tab visibility filter next to the ones the host loader already has. That mixin is not
 * registered under the bridge - one page switcher is enough - which would leave every method of this
 * interface throwing {@code AssertionError("Implemented by mixin")} for Fabric mods that use the API.
 * The interface bodies are rewritten to route onto the page state the loader keeps on the creative
 * screen instead, so both APIs describe the same pages.
 */
public final class CreativeTabCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger(CreativeTabCompat.class);

    // 26.1.2/w14a delegate onto the bridge accessors of the older paged inventory.
    private static final String CREATIVE_TAB_SCREEN_INTERFACE =
            "net/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen.class";

    /** Fabric interface method -> the screen method that answers it. */
    private static final Map<String, String> CREATIVE_TAB_DELEGATES = Map.of(
            "switchToPage(I)Z", "fabricBridgeSwitchToPage(I)Z",
            "getCurrentPage()I", "fabricBridgePageIndex()I",
            "getPageCount()I", "fabricBridgePageCount()I",
            "getTabsOnPage(I)Ljava/util/List;", "fabricBridgeTabsOnPage(I)Ljava/util/List;",
            "getPage(Lnet/minecraft/world/item/CreativeModeTab;)I", "fabricBridgePageOf(Lnet/minecraft/world/item/CreativeModeTab;)I",
            "hasAdditionalPages()Z", "fabricBridgeHasAdditionalPages()Z",
            "getSelectedTab()Lnet/minecraft/world/item/CreativeModeTab;", "fabricBridgeSelectedTab()Lnet/minecraft/world/item/CreativeModeTab;",
            "setSelectedTab(Lnet/minecraft/world/item/CreativeModeTab;)Z", "fabricBridgeSelectTab(Lnet/minecraft/world/item/CreativeModeTab;)Z");

    private static final String CREATIVE_TAB_SCREEN_OWNER =
            "net/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen";

    private CreativeTabCompat() {}

    public static byte[] bridgeApi(byte[] classBytes, String entryName) {
        if (!CREATIVE_TAB_SCREEN_INTERFACE.equals(entryName)) {
            return null;
        }
        try {
            var node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            var changed = false;
            for (var method : node.methods) {
                var target = CREATIVE_TAB_DELEGATES.get(method.name + method.desc);
                if (target == null) {
                    continue;
                }
                var targetName = target.substring(0, target.indexOf('('));
                var targetDesc = target.substring(target.indexOf('('));
                var argumentTypes = Type.getArgumentTypes(method.desc);

                method.instructions.clear();
                method.tryCatchBlocks.clear();
                method.localVariables = null;
                method.visibleLocalVariableAnnotations = null;
                method.invisibleLocalVariableAnnotations = null;

                var stack = 1;
                method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
                // The default body lives in the interface, so `this` is typed as the interface - the
                // call to the screen needs the cast spelled out or the verifier rejects it.
                method.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, CREATIVE_TAB_SCREEN_OWNER));
                // Slot, not parameter index: wide (long/double) parameters advance the cursor by two.
                var slot = 1;
                for (var argumentType : argumentTypes) {
                    method.instructions.add(new VarInsnNode(argumentType.getOpcode(Opcodes.ILOAD), slot));
                    slot += argumentType.getSize();
                    stack += argumentType.getSize();
                }
                method.instructions.add(new MethodInsnNode(
                        Opcodes.INVOKEVIRTUAL, CREATIVE_TAB_SCREEN_OWNER, targetName, targetDesc, false));
                method.instructions.add(new InsnNode(Type.getReturnType(method.desc).getOpcode(Opcodes.IRETURN)));
                method.maxStack = Math.max(stack, 1 + Type.getReturnType(method.desc).getSize());
                method.maxLocals = 1 + java.util.Arrays.stream(argumentTypes).mapToInt(Type::getSize).sum();
                changed = true;
            }
            var writer = new ClassWriter(0);
            if (!changed) {
                return null;
            }
            node.accept(writer);
            return writer.toByteArray();
        } catch (Exception e) {
            LOGGER.warn("[NeoFobric] Failed to bridge the Fabric creative tab page API in {}", entryName, e);
            return null;
        }
    }

}
