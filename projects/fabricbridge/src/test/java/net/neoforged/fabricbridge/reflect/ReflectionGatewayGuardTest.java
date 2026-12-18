package net.neoforged.fabricbridge.reflect;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ReflectionGatewayGuardTest {
    @Test
    void mainSourcesLoadClassesOnlyThroughReflect() throws IOException {
        Path sources = Path.of("src/main/java");
        assertTrue(Files.isDirectory(sources));
        var offenders = new ArrayList<String>();
        try (Stream<Path> files = Files.walk(sources)) {
            files.filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !path.endsWith("reflect/Reflect.java"))
                    .forEach(path -> {
                        try {
                            var lines = Files.readAllLines(path);
                            for (var i = 0; i < lines.size(); i++) {
                                var trimmed = lines.get(i).strip();
                                if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
                                    continue;
                                }
                                if (lines.get(i).contains("Class.forName(")) {
                                    offenders.add(path + ":" + (i + 1));
                                }
                            }
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    });
        }
        assertTrue(offenders.isEmpty(), "raw Class.forName outside Reflect: " + List.copyOf(offenders));
    }
}
