package com.clearing.core.architecture;

import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.UUID;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Executable architectural fitness suite enforcing Functional Core purity invariants
 * across {@code com.clearing.core..}.
 *
 * <p>Any violation of these rules fails the build during the {@code test} phase before
 * code can reach mutation testing or release packaging.</p>
 */
@AnalyzeClasses(
    packages = "com.clearing.core",
    importOptions = ImportOption.DoNotIncludeTests.class
)
public class CoreArchitectureTest {

    /**
     * 1. Zero Spring Framework or Jakarta Persistence coupling in the Functional Core.
     */
    @ArchTest
    static final ArchRule coreMustNotDependOnSpringOrPersistenceFrameworks =
        noClasses()
            .that().resideInAPackage("com.clearing.core..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "org.springframework..",
                "jakarta.persistence..",
                "jakarta.transaction..",
                "org.hibernate..",
                "org.flywaydb.."
            )
            .because("Functional Core must remain 100% decoupled from Spring, ORM, and Imperative Shell frameworks");

    /**
     * 2. Zero direct I/O, JDBC, network, or file-system access in the Functional Core.
     */
    @ArchTest
    static final ArchRule coreMustNotPerformDirectIoOrNetworking =
        noClasses()
            .that().resideInAPackage("com.clearing.core..")
            .and().resideOutsideOfPackage("com.clearing.core.iso20022..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "java.sql..",
                "javax.sql..",
                "java.net..",
                "java.nio.file..",
                "java.io.."
            )
            .because("All database, HTTP, Kafka, and file-system I/O belongs exclusively in clearing-shell");

    /**
     * 3. Zero non-deterministic system clock calls (now() must be injected from Imperative Shell).
     */
    @ArchTest
    static final ArchRule coreMustNotCallSystemClockNow =
        noClasses()
            .that().resideInAPackage("com.clearing.core..")
            .should().callMethod(Instant.class, "now")
            .orShould().callMethod(LocalDateTime.class, "now")
            .orShould().callMethod(LocalDate.class, "now")
            .orShould().callMethod(LocalTime.class, "now")
            .orShould().callMethod(ZonedDateTime.class, "now")
            .orShould().callMethod(OffsetDateTime.class, "now")
            .because("Timestamps must be injected deterministically by the Imperative Shell for reproducible testing");

    /**
     * 4. Zero non-deterministic random ID or number generation.
     */
    @ArchTest
    static final ArchRule coreMustNotGenerateRandomValues =
        noClasses()
            .that().resideInAPackage("com.clearing.core..")
            .should().callMethod(UUID.class, "randomUUID")
            .orShould().callMethod(Math.class, "random")
            .orShould().dependOnClassesThat().resideInAnyPackage(
                "java.util.Random",
                "java.security.SecureRandom",
                "java.util.concurrent.ThreadLocalRandom"
            )
            .because("Random UUIDs and numbers violate deterministic Functional Core guarantees");

    /**
     * 5. Zero IEEE 754 floating-point types (float / double) in domain or business logic.
     */
    @ArchTest
    static final ArchRule coreMustNotUseFloatingPointTypes =
        fields()
            .that().areDeclaredInClassesThat().resideInAPackage("com.clearing.core..")
            .and().areDeclaredInClassesThat().resideOutsideOfPackage("com.clearing.core.iso20022.generated..")
            .should(notHaveFloatingPointType())
            .because("Monetary and rate calculations must strictly use BigDecimal to prevent floating-point drift");

    /**
     * 6. Institutional Banker's Rounding enforcement: forbid RoundingMode.HALF_UP and biased modes.
     */
    @ArchTest
    static final ArchRule coreMustStrictlyUseBankersRoundingHalfEven =
        noClasses()
            .that().resideInAPackage("com.clearing.core..")
            .should().accessField(RoundingMode.class, "HALF_UP")
            .orShould().accessField(RoundingMode.class, "HALF_DOWN")
            .orShould().accessField(RoundingMode.class, "UP")
            .orShould().accessField(RoundingMode.class, "DOWN")
            .orShould().accessField(RoundingMode.class, "CEILING")
            .orShould().accessField(RoundingMode.class, "FLOOR")
            .because("All financial rounding must use RoundingMode.HALF_EVEN (Banker's Rounding) via MoneyMath");

    /**
     * 7. Domain records and models must never depend on engine, statemachine, or XML layers.
     */
    @ArchTest
    static final ArchRule domainLayerMustRemainSelfContained =
        classes()
            .that().resideInAPackage("com.clearing.core.domain..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                "java..",
                "com.clearing.core.domain.."
            )
            .because("Domain models must be pure, self-contained value types with zero outward dependencies");

    private static ArchCondition<JavaField> notHaveFloatingPointType() {
        return new ArchCondition<>("not have primitive or boxed float/double type") {
            @Override
            public void check(JavaField field, ConditionEvents events) {
                String typeName = field.getRawType().getFullName();
                if ("float".equals(typeName)
                        || "double".equals(typeName)
                        || "java.lang.Float".equals(typeName)
                        || "java.lang.Double".equals(typeName)) {
                    events.add(SimpleConditionEvent.violated(
                        field,
                        "Field " + field.getFullName() + " uses forbidden floating-point type: " + typeName
                    ));
                }
            }
        };
    }
}
