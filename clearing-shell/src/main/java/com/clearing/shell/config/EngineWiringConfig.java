package com.clearing.shell.config;

import com.clearing.core.engine.ClearingEngine;
import com.clearing.core.engine.FeeCalculator;
import com.clearing.core.engine.MultilateralNettingEngine;
import com.clearing.core.engine.SanctionsEvaluator;
import com.clearing.core.iso20022.Iso20022Pacs002Builder;
import com.clearing.core.iso20022.Iso20022Pacs008Parser;
import com.clearing.core.statemachine.PaymentStateMachine;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URL;
import java.time.Clock;
import java.util.Objects;

/**
 * Dependency Injection composition root bridging the pure Functional Core ({@code clearing-core})
 * with the Spring-managed Imperative Shell ({@code clearing-shell}).
 *
 * <p>Because {@code clearing-core} is strictly prohibited from using {@code @Service} or
 * {@code @Component} annotations, all pure domain engines, parsers, builders, and the
 * deterministic UTC {@link Clock} are instantiated explicitly here.</p>
 */
@Configuration
public class EngineWiringConfig {

    private static final String PACS008_XSD_CLASSPATH = "/xsd/pacs.008.001.08.xsd";
    private static final String PACS002_XSD_CLASSPATH = "/xsd/pacs.002.001.10.xsd";

    /**
     * Authoritative UTC system clock injected into Imperative Shell orchestrators
     * so tests can override it with {@link Clock#fixed} for end-to-end determinism.
     *
     * @return system UTC clock
     */
    @Bean
    public Clock systemUtcClock() {
        return Clock.systemUTC();
    }

    @Bean
    public FeeCalculator feeCalculator() {
        return new FeeCalculator();
    }

    @Bean
    public SanctionsEvaluator sanctionsEvaluator() {
        return new SanctionsEvaluator();
    }

    @Bean
    public ClearingEngine clearingEngine(
            FeeCalculator feeCalculator,
            SanctionsEvaluator sanctionsEvaluator) {
        return new ClearingEngine(feeCalculator, sanctionsEvaluator);
    }

    @Bean
    public MultilateralNettingEngine multilateralNettingEngine() {
        return new MultilateralNettingEngine();
    }

    @Bean
    public PaymentStateMachine paymentStateMachine() {
        return new PaymentStateMachine();
    }

    @Bean
    public Iso20022Pacs008Parser iso20022Pacs008Parser() {
        URL xsdUrl = Objects.requireNonNull(
            EngineWiringConfig.class.getResource(PACS008_XSD_CLASSPATH),
            "Missing required ISO 20022 schema on classpath: " + PACS008_XSD_CLASSPATH
        );
        return new Iso20022Pacs008Parser(xsdUrl);
    }

    @Bean
    public Iso20022Pacs002Builder iso20022Pacs002Builder() {
        URL xsdUrl = Objects.requireNonNull(
            EngineWiringConfig.class.getResource(PACS002_XSD_CLASSPATH),
            "Missing required ISO 20022 schema on classpath: " + PACS002_XSD_CLASSPATH
        );
        return new Iso20022Pacs002Builder(xsdUrl);
    }
}
