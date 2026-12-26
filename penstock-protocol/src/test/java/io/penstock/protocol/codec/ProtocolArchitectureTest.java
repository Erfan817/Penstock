package io.penstock.protocol.codec;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.*;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

class ProtocolArchitectureTest {
    @Test
    void productionCodeHasNoTransportIoOrSiblingModuleDependencies() {
        var classes = new ClassFileImporter().withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("io.penstock.protocol");
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "java.io..", "java.nio.file..", "java.net..", "org.springframework..", "reactor..",
                "io.penstock.core..", "io.penstock.bootstrap..", "io.penstock.governance..",
                "io.penstock.control..", "io.penstock.mcp..").check(classes);
    }

    @Test
    void publicCodecsAreNoArgumentAndNullMarked() throws ReflectiveOperationException {
        assertThat(OpenAiCodec.class.getConstructor().newInstance()).isInstanceOf(OpenAiCodec.class);
        assertThat(AnthropicCodec.class.getConstructor().newInstance()).isInstanceOf(AnthropicCodec.class);
        assertThat(OpenAiCodec.class.getPackage().isAnnotationPresent(NullMarked.class)).isTrue();
        assertThat(AnthropicCodec.class.getPackage().isAnnotationPresent(NullMarked.class)).isTrue();
    }
}
