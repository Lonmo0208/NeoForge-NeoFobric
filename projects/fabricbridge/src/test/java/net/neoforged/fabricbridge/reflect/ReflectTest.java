package net.neoforged.fabricbridge.reflect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class ReflectTest {
    static class Base {
        private int secret() {
            return 7;
        }

        private int hiddenField = 3;
    }

    static class Child extends Base {
        public Child() {}

        public Child(int ignored) {}

        public String ping(int a) {
            return "one-" + a;
        }

        public String ping(int a, int b) {
            return "two-" + a + b;
        }
    }

    @Test
    void findsAndOpensInheritedMethodsAndFields() throws Exception {
        var method = Reflect.findMethod(Child.class, "secret");
        assertNotNull(method);
        assertEquals(7, method.invoke(new Child()));

        var field = Reflect.findField(Child.class, "hiddenField");
        assertNotNull(field);
        field.setAccessible(true);
        assertEquals(3, field.get(new Child()));

        assertNull(Reflect.findMethod(Child.class, "missing"));
        assertNull(Reflect.findField(Child.class, "missing"));
    }

    @Test
    void resolvesPublicOverloadsAndDeclaredConstructorsByArity() throws Exception {
        var one = Reflect.findMethodByArity(Child.class, "ping", 1);
        assertEquals("one-5", one.invoke(new Child(1), 5));

        var two = Reflect.findMethodByArity(Child.class, "ping", 2);
        assertEquals("two-23", two.invoke(new Child(1), 2, 3));

        var ctor = Reflect.findConstructorByArity(Child.class, 1);
        assertNotNull(ctor.newInstance(42));
    }

    @Test
    void loadsClassesWithoutInitialisingOrReturnsNullWhenAbsent() throws Exception {
        assertEquals(Child.class, Reflect.load(Child.class.getName(), Child.class.getClassLoader()));
        assertNull(Reflect.loadOrNull("does.not.Exist", Child.class.getClassLoader()));
    }
}
