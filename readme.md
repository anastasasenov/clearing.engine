## clearing.engine: ISO 20022 Payment Clearing & Settlement Engine

[![License: MIT](https://shields.io)](https://opensource.org)
[![AI Assisted](https://shields.io)]()
[![Java 25](https://shields.io)](https://openjdk.org)
[![ISO 20022](https://shields.io)](https://iso20022.org)

A mission-critical interbank payment clearing and settlement engine built on Java 25 LTS and engineered around the Functional Core, Imperative Shell (FCIS) architectural pattern.

In interbank clearing (SEPA / TARGET2), a single rounding discrepancy or unhandled conditional branch leads to reconciliation breaks and regulatory penalties. Rather than testing code after implementation, this system subordinates its architecture to deterministic verification-achieving 70% Line & Branch Coverage, >=65% Mutation Coverage, and zero-touch automated releases without human intervention.


### Architecture

The repository is structured as a strict three-module Maven build where dependencies point exclusively inward toward the pure business core:

```text
iso20022-clearing-engine
    .github/workflows/zero-touch-release.yml   # Automated CI/CD & Quality Gates
    contracts/                                 # Source-of-Truth API Specifications
        asyncapi-kafka-contracts.yaml          # AsyncAPI 3.0.0 (Kafka topics & headers)
        openapi-centralbank-gateway.yaml       # OpenAPI 3.1.0 (RTGS & Sanctions REST API)
    clearing-core/                             # [1] Functional Core (Zero Spring, Zero I/O)
    clearing-shell/                            # [2] Imperative Shell (Kafka, PostgreSQL, REST)
    clearing-simulator/                        # [3] External Gateways (WireMock + OpenAPI Validator)
```

#### Core ( clearing-core )
* Pure & Deterministic: Contains all complex domain logic-ISO 20022 XML parsing/validation, tiered clearing fee calculation, AML/Sanctions screening, deterministic state machine transitions, and end-of-day multilateral netting.
* Strict Isolation Rules: Zero Spring annotations (@Service, @Transactional), zero JDBC/ORM dependencies, zero network/file I/O, and zero non-deterministic system calls (Instant.now(), LocalDateTime.now(), UUID.randomUUID(), Math.random()).
* Algebraic Domain Modeling: Uses immutable Java 25 record types and sealed interface hierarchies (ClearingDecision, TransitionResult, ParseResult) so the compiler enforces exhaustive pattern matching.

#### Shell ( clearing-shell )
* Thin Linear Coordinator: Handles Apache Kafka consumption (pacs.008), PostgreSQL persistence, Central Bank / Sanctions REST calls, and Transactional Outbox relaying (pacs.002).
* Zero Business Branching: Contains no domain if/else rules; reads state, invokes clearing-core, persists outcomes atomically, and emits events.

#### Simulators ( clearing-simulator )
* Programmable WireMock Stubs: Emulates the Central Bank RTGS / SEPA Gateway (ACCP, AC04, AM04, 503) and OFAC / EU / UN Sanctions Registries (RR04), verified directly against contracts/openapi-centralbank-gateway.yaml.


### Processing Flow

```text
  [Inbound Kafka: clearing.iso20022.pacs008.inbound]
                         |
                         V
          - - - - - - - - - - - - - - - -
         |   Iso20022Pacs008Parser       | --(Invalid / XXE / XSD Fail: FF01)--> [DLQ Topic]
         |   (W3C XSD + XXE Hardened)    |
          - - - - - - - - - - - - - - - -
                         | PaymentInstruction (Immutable Record)
                         V
          - - - - - - - - - - - - - - - -
         |   PostgreSQL Registration     | --(Duplicate UETR)--> [Idempotent Skip]
         |   (state = INITIATED, v = 0)  |
          - - - - - - - - - - - - - - - -
                         |
                         V
          - - - - - - - - - - - - - - - -
         |   SanctionsGatewayClient      | --(POST /sanctions/screen, Fail-Closed)
          - - - - - - - - - - - - - - - -
                         |
                         V
          - - - - - - - - - - - - - - - -
         |   ClearingEngine (Pure Core)  | --(RR04 / AC04 / AM04)--> [REJECTED + Outbox pacs.002]
         |   Fees (HALF_EVEN) & Liquidity|
          - - - - - - - - - - - - - - - -
                         | ClearingDecision.Approved
                         V
          - - - - - - - - - - - - - - - -
         |   Reserve Liquidity (DB Tx)   | --(Optimistic Lock: RESERVE entry in ledger_entries)
          - - - - - - - - - - - - - - - -
                         |
                         V
          - - - - - - - - - - - - - - - -
         |  CentralBankSettlementClient  | --(POST /settlements, Idempotency-Key: UETR)
          - - - - - - - - - - - - - - - -
                 |               |
          (Status: ACCP)  (Status: RJCT - AC04/AM04)
                 |               |
                 V               V
    [Finalize DEBIT/CREDIT] [Release Reserved Funds]
    [state = SETTLED]       [state = REJECTED]
                 |               |
                  ---------------
                         |
                         V
          - - - - - - - - - - - - - - - -
         |   Transactional Outbox Table  | --> [OutboxKafkaRelay] --> [pacs.002.outbound]
          - - - - - - - - - - - - - - - -
```


### Financial & Engineering Standards

#### Banker's Rounding (RoundingMode.HALF_EVEN) & DECIMAL128
* Floating-point primitives (float, double) are strictly banned across the codebase.
* Intermediate fee and FX rate computations execute with MathContext.DECIMAL128 (34 significant digits) inside MoneyMath.
* Final amounts are scaled to the official ISO 4217 minor-unit precision (EUR/BGN = 2 decimals, JPY = 0 decimals, KWD = 3 decimals) using RoundingMode.HALF_EVEN, eliminating upward statistical drift across millions of transactions.

#### ISO 20022 Anti-Corruption Layer (ACL)
* JAXB bindings are generated at build time from pacs.008.001.08.xsd and pacs.002.001.10.xsd into com.clearing.core.iso20022.generated.* (excluded from coverage gates).
* Inbound XML is validated against the W3C XSD schema with external DTDs/schemas disabled (XXE protection) and mapped immediately into immutable domain records.

#### Deterministic Finite State Machine
Every payment lifecycle transition is governed by PaymentStateMachine.apply(State, Event):

```text
Current State  Triggering Event  Next State  ISO 20022 Code 
 -------------  ----------------  ----------  --------------
 INITIATED  PASS_AML  AML_CHECKED  - 
 INITIATED  FAIL_AML  REJECTED  RR04 (Regulatory Reason) 
 AML_CHECKED  RESERVE_FUNDS  FUNDS_RESERVED  - 
 AML_CHECKED  INSUFFICIENT_FUNDS  REJECTED  AM04 (Insufficient Funds) 
 FUNDS_RESERVED  SUBMIT_CLEARING  CLEARED  - 
 FUNDS_RESERVED  REJECT_BY_CENTRAL_BANK  REJECTED  AC04 (Closed Account) 
 CLEARED  CONFIRM_SETTLEMENT  SETTLED  - 
 CLEARED  REJECT_BY_CENTRAL_BANK  REJECTED  AC04 (Closed Account) 
 SETTLED / REJECTED  *Any Event*  InvalidTransition  - (Immutable Terminal State) 
```

#### Append-Only Double-Entry Ledger & Transactional Outbox
* Database Immutability: A PostgreSQL BEFORE UPDATE OR DELETE trigger (trg_immutable_ledger) blocks any modification or deletion of historical rows in ledger_entries.
* Optimistic Locking: participant_accounts and payment_instructions enforce monotonic version checks to prevent concurrent double-spending.
* Atomic Outbox: Outbound pacs.002.001.10 XML reports are written into outbox_events inside the same ACID transaction as ledger postings and relayed via FOR UPDATE SKIP LOCKED.

---

### Automated Quality Gates

Running mvn verify enforces five automated quality gates that fail the build on any regression:

1. ArchUnit Architectural Fitness (CoreArchitectureTest): Blocks Spring, JDBC, I/O, Instant.now(), LocalDateTime.now(), UUID.randomUUID(), float/double, and RoundingMode.HALF_UP in clearing-core.
2. Line & Branch Coverage (jacoco:check): Fails the build if line or branch coverage in clearing-core drops below 0.70 (70%).
3. Exhaustive State Machine Matrix (PaymentStateMachineTest): Dynamically tests all 6 x 7 = 42 (State x Event) combinations.
4. >=65% Mutation Coverage (pitest:mutationCoverage): Executes STRONGER mutators against clearing-core to verify that boundary conditions (>= 700.00, HALF_EVEN midpoints) kill surviving mutants.
5. Contract & Testcontainers E2E Verification (SimulatorContractTest & ClearingEndToEndIT): Validates HTTP interactions against OpenAPI 3.1.0 and exercises full Kafka -> PostgreSQL -> WireMock -> Outbox flows.


### Prerequisites

* Java 25 LTS
* Apache Maven 3.9+
* Docker (required for Testcontainers PostgreSQL & Kafka in ClearingEndToEndIT)


### Build
```bash
# Execute full compilation, JAXB XSD generation, ArchUnit, 70% JaCoCo, PITest, and Testcontainers E2E
mvn clean compile
mvn clean package
```

### Test Core/Coverage/Mutation
```bash
mvn clean test
mvn -pl clearing-core clean verify
```

### Run Shell Locally
```bash
Configure environment variables (or use defaults in application.yml)

export CLEARING_DB_URL=jdbc:postgresql://localhost:5432/clearing_db
export CLEARING_DB_USER=clearing_app
export CLEARING_DB_PASSWORD=clearing_secret
export CLEARING_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
export CLEARING_CENTRALBANK_BASE_URL=http://localhost:8089/api/v1
mvn -pl clearing-shell spring-boot:run
```

Standardized ISO 20022 Rejection Codes

    Code	ISO 20022 Name	Trigger Condition
    AC04	Closed Account Number	Debtor account is CLOSED/FROZEN or Central Bank reports closed beneficiary account.
    AM04	Insufficient Funds	Available debtor liquidity is less than principalAmount + appliedFee or RTGS liquidity fails.
    RR04	Regulatory Reason	Positive match on OFAC SDN, EU Consolidated, or UN Security Council watchlists (or missing IBAN).
    FF01	Invalid File Format	Malformed XML, XSD schema violation, missing UTC offset/UETR, or currency mismatch.

    
### future dev

* 100% Line & Branch Coverage
* 95% Mutation Coverage
* PostgreSQL 19 / Oralce 26 performance improvements
