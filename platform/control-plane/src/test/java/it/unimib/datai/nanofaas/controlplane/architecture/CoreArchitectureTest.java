package it.unimib.datai.nanofaas.controlplane.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.Source;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import it.unimib.datai.nanofaas.controlplane.api.FunctionController;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerControl;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerSelection;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingTicket;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The composition-level architecture rules for the scheduler work (issue #208, Task 13).
 *
 * <p>The analyzed packages include the optional modules, not only the core: a scheduling
 * strategy is contributed by a module, and its dependency direction is the one thing the build
 * graph of this module cannot see (the core depends on the modules at runtime only).
 *
 * <p>Widening the import set widens the two rules that select their subjects by <em>exclusion</em>
 * rather than by package: R2 ({@code resideOutsideOfPackage("..api..")}) and P22
 * ({@code resideOutsideOfPackage("..execution..")}) now also have module classes in their scope.
 * They are green with them today, and that is the strict direction — a module that trips one is
 * looking at a rule the core already obeys — but it is a widening, not a no-op: a module author
 * can now hit a rule the module's own architecture test never mentions.
 *
 * <p>The four contract namespaces ({@code controlplaneapi}, {@code executionruntimeapi},
 * {@code offloadapi}, {@code syncqueueapi}) are imported too, so that their ownership rule (R7)
 * has subjects. They are distinct from the core's implementation packages; the core and the
 * execution runtime still share {@code controlplane..} package names, which is why ownership
 * there (R6) is checked by origin rather than by package.
 */
@AnalyzeClasses(packages = {
        "it.unimib.datai.nanofaas.controlplane..",
        "it.unimib.datai.nanofaas.controlplaneapi..",
        "it.unimib.datai.nanofaas.executionruntimeapi..",
        "it.unimib.datai.nanofaas.offloadapi..",
        "it.unimib.datai.nanofaas.syncqueueapi..",
        "it.unimib.datai.nanofaas.modules.."},
        importOptions = {ImportOption.DoNotIncludeTests.class, CoreArchitectureTest.DoNotIncludeTestFixtures.class})
class CoreArchitectureTest {

    // R1: the core must contain no cycles between its top-level packages.
    @ArchTest
    static final ArchRule core_packages_are_free_of_cycles =
            slices().matching("..controlplane.(*)..").should().beFreeOfCycles();

    // R2: api is the entry point: classes outside api must not depend on api.
    @ArchTest
    static final ArchRule api_is_the_only_entry_point =
            noClasses()
                    .that().resideOutsideOfPackage("..controlplane.api..")
                    .should().dependOnClassesThat().resideInAPackage("..controlplane.api..")
                    .as("the api layer is the entry point: lower layers must not reach back into it");

    @ArchTest
    static final ArchRule raw_json_does_not_depend_on_control_plane_orchestration =
            noClasses().that().resideInAPackage("..controlplane.json..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..controlplane.api..", "..controlplane.registry..",
                            "..controlplane.service..", "..nanofaas.execution..", "..nanofaas.scheduler..");

    @ArchTest
    static final ArchRule catalog_codec_does_not_depend_on_storage_or_orchestration =
            noClasses().that().resideInAPackage("..controlplane.registry.catalog..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "java.nio.file..", "java.nio.channels..", "..controlplane.api..",
                            "..controlplane.deployment..", "..modules..");

    // R3: the core never depends on the modules (SPI optionality: the core works without them).
    @ArchTest
    static final ArchRule core_does_not_depend_on_modules =
            noClasses()
                    .that().resideInAPackage("..controlplane..")
                    .should().dependOnClassesThat().resideInAPackage("..modules..")
                    .as("the core must work without optional modules (SPI)");

    // R4: the direction is api -> service -> dispatch: lower layers must not reach back into service.
    @ArchTest
    static final ArchRule lower_layers_do_not_depend_on_service =
            noClasses()
                    .that().resideInAnyPackage(
                            "..controlplane.dispatch..",
                            "..controlplane.execution..",
                            "..controlplane.deployment..")
                    .should().dependOnClassesThat().resideInAPackage("..controlplane.service..")
                    .as("dispatch, execution and deployment must not depend on service");

    /**
     * P22: only the execution package may publish a terminal state.
     *
     * <p>{@code ExecutionRecord.beginSettlement} and {@code publishTerminal} are the two calls that
     * actually make an outcome final. Everything else — the completion handler, the queue modules
     * through {@code QueueLifecycle}, the offload gateway, the administrative-expiry path — asks
     * the owner through {@code ExecutionStore.settle}, which delegates to the single
     * {@code ExecutionLifecycle}. A second caller of these two methods would be a second terminal
     * owner, which is exactly what invariants I1 and I3 forbid: two owners can disagree about the
     * one result an execution is allowed to have.</p>
     */
    @ArchTest
    static final ArchRule only_the_execution_owner_publishes_a_terminal_state =
            noClasses()
                    .that().resideOutsideOfPackage("..controlplane.execution..")
                    .should().callMethodWhere(
                            com.tngtech.archunit.core.domain.JavaCall.Predicates.target(
                                    com.tngtech.archunit.core.domain.properties.HasName.Predicates
                                            .nameMatching("beginSettlement|publishTerminal"))
                                    .and(com.tngtech.archunit.core.domain.JavaCall.Predicates.target(
                                            com.tngtech.archunit.core.domain.properties.HasOwner.Predicates
                                                    .With.owner(com.tngtech.archunit.core.domain.JavaClass.Predicates
                                                            .assignableTo("it.unimib.datai.nanofaas.controlplane"
                                                                    + ".execution.ExecutionRecord")))))
                    .as("only the execution package may publish a terminal state");

    // R6: the controlplane namespace belongs to the core and to the mandatory execution runtime,
    // and to nothing else. Task 9 (issue #208) moved execution ownership (the store, capacity and
    // input classes) into :execution-runtime under their existing package names, so the two still
    // share packages and ownership is decided by origin. The contracts no longer live here: the
    // core's own are in controlplaneapi.., the engine's, offload's and sync-queue's in their
    // owners' flat packages (R7). An optional module, an SDK, a service or a contract library
    // claiming a package in this namespace is a violation, which is what this rule exists to catch.
    @ArchTest
    static final ArchRule controlplane_namespace_is_owned_by_core =
            classes()
                    .that().resideInAPackage("it.unimib.datai.nanofaas.controlplane..")
                    .should(haveSourceIn("the control-plane module or its execution runtime",
                            CoreArchitectureTest::isCoreSource, CoreArchitectureTest::isRuntimeSource))
                    .as("classes in the controlplane namespace must live in the control-plane "
                            + "module or its mandatory execution runtime");

    /**
     * R7: contracts live in their owners' artifacts. Scheduler contracts retain their
     * original package for external strategies, so select their owners by class name.
     */
    private static final Map<String, Class<?>> CONTRACT_NAMESPACES = Map.of(
            "it.unimib.datai.nanofaas.controlplaneapi..", FunctionCatalogView.class);
    private static final Set<String> SCHEDULER_CONTRACTS = Set.of(SchedulerControl.class.getName(),
            SchedulerSelection.class.getName(), SchedulingIndex.class.getName(),
            SchedulingStrategy.class.getName(), SchedulingTicket.class.getName());

    @ArchTest
    static void contract_namespaces_are_owned_by_their_artifact(JavaClasses classes) {
        CONTRACT_NAMESPACES.forEach((namespace, marker) -> {
            URI owner = codeSourceOf(marker);
            classes()
                    .that().resideInAPackage(namespace)
                    .should(haveSourceIn("the artifact that publishes " + marker.getSimpleName(),
                            uri -> isFromCodeSource(uri, owner)))
                    .check(classes);
        });
        var syncApi = "it.unimib.datai.nanofaas.syncqueueapi.SyncAdmissionPolicy";
        if (classes.contain(syncApi)) {
            URI owner = codeSourceOf(classes.get(syncApi).reflect());
            classes().that().resideInAPackage("it.unimib.datai.nanofaas.syncqueueapi..")
                    .should(haveSourceIn(":sync-queue-api", uri -> isFromCodeSource(uri, owner)))
                    .check(classes);
        }
        var offloadApi = "it.unimib.datai.nanofaas.offloadapi.OffloadGateway";
        if (classes.contain(offloadApi)) {
            URI owner = codeSourceOf(classes.get(offloadApi).reflect());
            classes().that().resideInAPackage("it.unimib.datai.nanofaas.offloadapi..")
                    .should(haveSourceIn(":offload-api", uri -> isFromCodeSource(uri, owner)))
                    .check(classes);
        }
        var schedulerContract = new DescribedPredicate<JavaClass>("a scheduler contract") {
            @Override
            public boolean test(JavaClass type) {
                return SCHEDULER_CONTRACTS.contains(type.getName());
            }
        };
        URI scheduler = codeSourceOf(SchedulingStrategy.class);
        URI execution = codeSourceOf(InvocationTask.class);
        classes().that(schedulerContract)
                .should(haveSourceIn(":scheduler-api", uri -> isFromCodeSource(uri, scheduler)))
                .check(classes);
        classes().that(resideInAPackage("it.unimib.datai.nanofaas.executionruntimeapi..")
                        .and(not(schedulerContract)))
                .should(haveSourceIn(":execution-runtime-api", uri -> isFromCodeSource(uri, execution)))
                .check(classes);
    }

    @SafeVarargs
    private static ArchCondition<JavaClass> haveSourceIn(String owners, Predicate<URI>... origins) {
        return new ArchCondition<>("have their class file under " + owners) {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                // ArchUnit 1.4.1 dropped SourceCodeLocation's source-path accessor, so read the
                // source URI instead; it can point to either a classes directory or a JAR.
                URI source = item.getSource().map(Source::getUri).orElse(null);
                if (source == null || Arrays.stream(origins).noneMatch(origin -> origin.test(source))) {
                    events.add(SimpleConditionEvent.violated(item,
                            item.getDescription() + " does not live in " + owners + " (" + source + ")"));
                }
            }
        };
    }

    /**
     * A strategy implements a scheduling POLICY and nothing else: it holds no threads, no meters,
     * no callbacks and no store, so the engine can swap one for another without either side
     * knowing. That is what the {@code SchedulingIndex} contract already promises in prose; this
     * rule is the bytecode check behind it, and it is the one direction the build graph cannot
     * see from here — {@code :control-plane} has the queue modules on its RUNTIME classpath only,
     * so the modules' own {@code ArchitectureTest}s (which name the core implementations they
     * refuse) are the other half.
     *
     * <p>Whitelisted rather than blacklisted, and by package rather than by class: a whitelist
     * notices a dependency someone adds later, where a list of forbidden names only notices the
     * ones that were already there. See {@link #scheduling_policy_dependencies()} for exactly what
     * is allowed.
     *
     * <p>What this forbids in particular: the engine and its mutable store
     * ({@code ..controlplane.execution}, {@code it.unimib.datai.nanofaas.execution}, {@code it.unimib.datai.nanofaas.scheduler}), which would
     * be a cycle the moment the engine switched strategies, and Spring, which would mean a
     * strategy registered by annotation scanning or reflection instead of being handed to
     * {@code StrategyRegistry}'s constructor.
     */
    @ArchTest
    static final ArchRule scheduling_policies_depend_on_the_execution_runtime_api_alone =
            classes().that(scheduling_policy_types())
                    .should().onlyDependOnClassesThat(scheduling_policy_dependencies())
                    .as("a scheduling strategy depends on execution-runtime-api and the values it "
                            + "names, never on the runtime, a mutable store or Spring")
                    // A core-only profile selects no queue module, hence no strategy; the subjects
                    // guard below pins them per profile, so an empty set here is checked, not silent.
                    .allowEmptyShould(true);

    /**
     * What a policy is allowed to name: the execution-runtime-api contracts it implements, the value types those
     * contracts carry ({@code FunctionGeneration}), the JDK — and the indexes it is a factory for,
     * which is how {@code newIndex()} constructs its own nested index. Naming the indexes rather
     * than the modules they live in keeps the rest of each module out (a queue manager, a gateway,
     * a Spring configuration are all still refused), and it stays correct for a strategy added
     * later without anyone having to extend a package list.
     */
    private static DescribedPredicate<JavaClass> scheduling_policy_dependencies() {
        return resideInAPackage("it.unimib.datai.nanofaas.executionruntimeapi..")
                .or(resideInAPackage("java.."))
                .or(resideInAPackage("javax.."))
                .or(assignableTo("it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex")
                        .and(resideInAPackage("it.unimib.datai.nanofaas.modules..")))
                .as("execution-runtime-api (the scheduling contracts and the values they name), "
                        + "the JDK, and the indexes a policy builds");
    }

    private static DescribedPredicate<JavaClass> scheduling_policy_types() {
        return assignableTo("it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy")
                .or(assignableTo("it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex"))
                // execution-runtime-api is where those contracts live; the rule is about the
                // implementations of them.
                .and(not(resideInAPackage("it.unimib.datai.nanofaas.executionruntimeapi..")))
                .as("types implementing the scheduling contracts outside execution-runtime-api");
    }

    /**
     * An ArchUnit rule over an empty (or partial) import set is vacuously true, which is exactly
     * how a rule like the one above stops meaning anything: a package renamed out from under the
     * {@code @AnalyzeClasses} list, or a module dropped from the classpath, would leave it green
     * and silent. This pins the SUBJECTS, not just the import: one strategy and the index it
     * builds, per queue module the profile selected. A new strategy fails here until it is added,
     * which is the reviewable step this guard is for.
     */
    @ArchTest
    static void the_scheduling_policy_rule_has_exactly_the_subjects_the_profile_selected(JavaClasses classes) {
        String selected = System.getProperty("nanofaas.selectedControlPlaneModules");
        if (selected == null) {
            // Not a Gradle-profile run (an IDE run of the class alone): nothing to compare to.
            return;
        }
        List<String> expected = new ArrayList<>();
        if (List.of(selected.split(",")).contains("async-queue")) {
            expected.addAll(List.of("PerFunctionSchedulingStrategy", "PerFunctionIndex"));
        }
        if (List.of(selected.split(",")).contains("sync-queue")) {
            expected.addAll(List.of("SharedQueueSchedulingStrategy", "SharedQueueIndex"));
        }

        assertThat(classes.stream()
                .filter(scheduling_policy_types())
                .map(JavaClass::getSimpleName)
                .toList())
                .as("the strategy rule's subjects for the selected profile [%s]", selected)
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    static boolean isCoreSource(URI uri) {
        return isFromCodeSource(uri, codeSourceOf(FunctionController.class));
    }

    static boolean isContractSource(URI uri) {
        return isFromCodeSource(uri, codeSourceOf(FunctionCatalogView.class));
    }

    static boolean isSchedulerSource(URI uri) {
        return isFromCodeSource(uri, codeSourceOf(SchedulerEngine.class));
    }

    static boolean isRuntimeSource(URI uri) {
        return isFromCodeSource(uri, codeSourceOf(ExecutionRecord.class));
    }

    static boolean isFromCodeSource(URI classUri, URI codeSourceUri) {
        if (classUri == null || codeSourceUri == null) {
            return false;
        }
        URI owner = codeSourceUri.normalize();
        if ("jar".equals(classUri.getScheme())) {
            String entry = classUri.getRawSchemeSpecificPart();
            int separator = entry.indexOf("!/");
            return separator >= 0 && URI.create(entry.substring(0, separator)).normalize().equals(owner);
        }
        if (!owner.toString().endsWith("/")) {
            return false;
        }
        URI source = classUri.normalize();
        URI relative = owner.relativize(source);
        return !relative.equals(source) && !relative.isAbsolute() && !relative.getPath().isEmpty();
    }

    /** Test fixtures are test code too: the rules here govern what ships. */
    static final class DoNotIncludeTestFixtures implements ImportOption {
        @Override
        public boolean includes(com.tngtech.archunit.core.importer.Location location) {
            return !location.contains("/testFixtures/") && !location.contains("-test-fixtures.jar");
        }
    }

    private static URI codeSourceOf(Class<?> marker) {
        var source = marker.getProtectionDomain().getCodeSource();
        return source == null ? null : URI.create(source.getLocation().toExternalForm());
    }
}
