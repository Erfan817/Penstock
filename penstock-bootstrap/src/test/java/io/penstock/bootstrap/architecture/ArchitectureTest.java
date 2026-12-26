package io.penstock.bootstrap.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

/** M0 / NFR-1 / NFR-8 module and nonblocking constraints. */
class ArchitectureTest {

    private static final List<String> MODULES = List.of("protocol", "core", "governance", "mcp", "control");
    private static final String[] DATA_PLANE = {
            "io.penstock.protocol..", "io.penstock.core..", "io.penstock.governance..", "io.penstock.mcp.."
    };
    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.penstock");

    @Test
    void commonHasNoFrameworkDependencies() {
        noClasses().that().resideInAPackage("io.penstock.common..")
                .should().dependOnClassesThat()
                .resideOutsideOfPackages("io.penstock.common..", "java..", "org.jspecify..")
                .check(CLASSES);
    }

    @Test
    void businessModulesOnlyCollaborateThroughCommon() {
        for (var module : MODULES) {
            var forbidden = MODULES.stream().filter(other -> !other.equals(module))
                    .map(other -> "io.penstock." + other + "..")
                    .collect(java.util.stream.Collectors.toList());
            forbidden.add("io.penstock.bootstrap..");
            noClasses().that().resideInAPackage("io.penstock." + module + "..")
                    .should().dependOnClassesThat().resideInAnyPackage(forbidden.toArray(String[]::new))
                    .allowEmptyShould(true) // M0 modules contain package metadata until MVP implementations land.
                    .check(CLASSES);
        }
    }

    @Test
    void dataPlaneDoesNotUseBlockingIo() {
        noClasses().that().resideInAnyPackage(DATA_PLANE)
                .should().dependOnClassesThat().resideInAnyPackage(
                        "java.sql..", "javax.sql..", "java.io..", "java.nio.file..",
                        "org.springframework.jdbc..", "org.springframework.web.client..")
                .allowEmptyShould(true).check(CLASSES);
        for (var name : List.of("block", "blockFirst", "blockLast", "toIterable", "toStream")) {
            noClasses().that().resideInAnyPackage(DATA_PLANE)
                    .should().callMethodWhere(com.tngtech.archunit.base.DescribedPredicate.describe(
                            "blocking Reactor method " + name,
                            call -> call.getTargetOwner().getPackageName().startsWith("reactor.core.publisher")
                                    && call.getName().equals(name)))
                    .allowEmptyShould(true).check(CLASSES);
        }
        noClasses().that().resideInAnyPackage(DATA_PLANE)
                .should().callMethodWhere(com.tngtech.archunit.base.DescribedPredicate.describe(
                        "Thread.sleep", call -> call.getTargetOwner().isEquivalentTo(Thread.class)
                                && call.getName().equals("sleep")))
                .allowEmptyShould(true).check(CLASSES);
    }

    @Test
    void controllersDoNotAccessRepositoriesDirectly() {
        noClasses().that().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat().haveSimpleNameEndingWith("Repository")
                .allowEmptyShould(true).check(CLASSES);
    }

    @Test
    void declaredModuleDependenciesFollowOwnershipMatrixEvenBeforeCodeExists() throws Exception {
        Path root = Path.of(System.getProperty("penstock.project-root"));
        for (var module : List.of("common", "protocol", "core", "governance", "mcp", "control")) {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            try (var input = Files.newInputStream(root.resolve("penstock-" + module).resolve("pom.xml"))) {
                var document = factory.newDocumentBuilder().parse(input);
                var dependencies = document.getElementsByTagName("dependency");
                for (int i = 0; i < dependencies.getLength(); i++) {
                    var dependency = (Element) dependencies.item(i);
                    var group = text(dependency, "groupId");
                    var artifact = text(dependency, "artifactId");
                    var scope = text(dependency, "scope");
                    if (group.equals("io.penstock")) {
                        assertThat(artifact).as("%s module dependency", module).isEqualTo("penstock-common");
                        assertThat(module).isNotEqualTo("common");
                    }
                    if (module.equals("common") && !scope.equals("test")) {
                        assertThat(group).as("common production dependency").isEqualTo("org.jspecify");
                    }
                }
            }
        }
    }

    private static String text(Element dependency, String name) {
        var nodes = dependency.getElementsByTagName(name);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }
}
