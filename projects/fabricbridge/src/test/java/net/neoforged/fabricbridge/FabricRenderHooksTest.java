package net.neoforged.fabricbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class FabricRenderHooksTest {
    interface Marker {}
    interface ExtendedMarker extends Marker {}
    static class Base implements ExtendedMarker, Runnable {
        @Override
        public void run() {}
    }

    @Test
    void typeImplementsWalksInterfacesAndSuperclasses() {
        assertTrue(FabricRenderHooks.typeImplements(Base.class, "java.lang.Runnable"));
        assertTrue(FabricRenderHooks.typeImplements(Base.class, Marker.class.getName()));
        assertTrue(FabricRenderHooks.typeImplements(ArrayList.class, "java.util.List"));
        assertTrue(FabricRenderHooks.typeImplements(Base.class, Base.class.getName()));
        assertFalse(FabricRenderHooks.typeImplements(String.class, "java.lang.Runnable"));
        assertFalse(FabricRenderHooks.typeImplements(null, "java.lang.Runnable"));
    }

    @Test
    void publicMethodFindsPublicAndNonPublicDeclarations() throws Exception {
        var size = FabricRenderHooks.publicMethod(ArrayList.class, "size", 0);
        assertEquals(0, size.invoke(new ArrayList<>()));

        var anonymous = new Object() {
            public String hidden() {
                return "ok";
            }
        };
        var hidden = FabricRenderHooks.publicMethod(anonymous.getClass(), "hidden", 0);
        assertNotNull(hidden);
        assertTrue(hidden.canAccess(anonymous));
        assertEquals("ok", hidden.invoke(anonymous));
    }

    @Test
    void publicMethodRejectsUnknownShape() {
        assertThrows(java.lang.NoSuchMethodException.class,
                () -> FabricRenderHooks.publicMethod(String.class, "missing", 1));
    }
}
