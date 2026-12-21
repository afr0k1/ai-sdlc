package dev.devflow;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import dev.devflow.process.FlowCli;
import dev.devflow.proposal.AutonomousEditCli;
import dev.devflow.proposal.FrontendPilotProposalCli;
import dev.devflow.proposal.PilotProposalCli;
import dev.devflow.evidence.EvidenceCli;
import dev.devflow.extension.DevFlowExtension.Stage;
import dev.devflow.extension.ExtensionRegistry;

import static dev.devflow.DeliveryWorkflow.*;

@SpringBootApplication
public class DevFlowApplication {
    public static void main(String[] args) {
        if (FrontendPilotProposalCli.rendering(args)) {
            int result = FrontendPilotProposalCli.render(args);
            if (result != 0) {
                System.exit(result);
            }
            return;
        }
        if (PilotProposalCli.rendering(args)) {
            int result = PilotProposalCli.render(args);
            if (result != 0) {
                System.exit(result);
            }
            return;
        }
        if (EvidenceCli.requested(args)) {
            int result = EvidenceCli.run(args);
            if (result != 0) {
                System.exit(result);
            }
            return;
        }
        if (FlowCli.requested(args)) {
            FlowCli.main(args);
            return;
        }
        boolean frontendProposal = FrontendPilotProposalCli.proposing(args);
        if (frontendProposal) {
            FrontendPilotProposalCli.validateProposalArguments(args);
        }
        if (frontendProposal || AutonomousEditCli.requested(args)
                || java.util.Arrays.asList(args).contains("--pilot-propose")) {
            try (var context = SpringApplication.run(DevFlowApplication.class, args)) {
                if (!context.isActive()) {
                    throw new IllegalStateException("Pilot model context did not start");
                }
            }
            return;
        }
        SpringApplication.run(DevFlowApplication.class, args);
    }

    @Bean
    @Profile("!server")
    ApplicationRunner run(ApplicationContext context, ExtensionRegistry extensions,
                          @Qualifier("analystChatModel") ObjectProvider<ChatModel> analystModel) {
        return args -> {
            Consumer<String> log = System.out::println;
            if (FrontendPilotProposalCli.proposing(args.getSourceArgs())) {
                FrontendPilotProposalCli.propose(args.getSourceArgs(), extensions, () -> requiredModel(context, ChatModel.class));
                return;
            }
            if (args.containsOption("pilot-propose")) {
                PilotProposalCli.propose(args.getSourceArgs(), extensions, () -> requiredModel(context, ChatModel.class));
                return;
            }
            if (AutonomousEditCli.requested(args.getSourceArgs())) {
                AutonomousEditCli.run(args.getSourceArgs(), requiredModel(context, ChatModel.class));
                return;
            }
            if (args.containsOption("task")) {
                var model = analystModel.getIfUnique();
                if (model == null) {
                    throw new IllegalStateException("Configure the analyst model provider in config/models.properties");
                }
                var analyst = new RagAnalyst(model,
                        requiredModel(context, EmbeddingModel.class), log);
                var draft = analyst.collect(option(args, "task", ""), List.of(), extensions.context(Stage.REQUIREMENTS));
                DeliveryWorkflow.logSpec(draft, log);
                log.accept(draft.questions().isEmpty() ? "WAITING_APPROVAL" : "NEEDS_INPUT");
                return;
            }
            if (args.containsOption("scope")) {
                throw new IllegalArgumentException("--scope was replaced by --spring.profiles.active=backend, frontend or fullstack (choose one)");
            }
            var scope = demoScope(context.getEnvironment());
            log.accept("СИМУЛЯЦИЯ · согласование, код и результаты проверок заданы примером.");
            var status = demo(scope).run("Фильтр заказов по статусу", spec -> true, log);
            log.accept(status.name());
        };
    }

    private static <T> T requiredModel(ApplicationContext context, Class<T> type) {
        T model = context.getBeanProvider(type).getIfUnique();
        if (model == null) {
            throw new IllegalStateException("Configure one model provider in config/models.properties (" + type.getSimpleName() + ")");
        }
        return model;
    }

    private static Scope demoScope(Environment environment) {
        Scope selected = null;
        for (Scope scope : Scope.values()) {
            if (environment.matchesProfiles(scope.name().toLowerCase(Locale.ROOT))) {
                if (selected != null) {
                    throw new IllegalArgumentException("Select only one DevFlow demo profile: backend, frontend or fullstack");
                }
                selected = scope;
            }
        }
        return selected == null ? Scope.FULLSTACK : selected;
    }

    private static String option(ApplicationArguments args, String key, String fallback) {
        var values = args.getOptionValues(key);
        if (values == null) return fallback;
        if (values.size() != 1 || values.getFirst().isBlank()) {
            throw new IllegalArgumentException("Expected one value for --" + key);
        }
        return values.getFirst();
    }

    static DeliveryWorkflow demo(Scope scope) {
        return new DeliveryWorkflow(
                task -> new Spec(task, List.of(
                        new Criterion("AC-1", "При выборе PAID видны только оплаченные заказы.", List.of("demo")),
                        new Criterion("AC-2", "Сброс фильтра возвращает все доступные заказы.", List.of("demo"))),
                        List.of()),
                spec -> new Plan(scope, "GET /orders · необязательный status=PAID"),
                (spec, plan, previous, feedback) -> new Patch("orders-api/" + (previous == null ? "v1" : "v2")),
                (spec, plan, previous, feedback) -> new Patch("orders-ui/" + (previous == null ? "v1" : "v2")),
                (spec, plan, patches) -> patches.values().stream().anyMatch(p -> p.reference().endsWith("v1"))
                        ? new Report(false, "При сбросе фильтра список пуст. Ожидались все доступные заказы.")
                        : new Report(true, "Оба критерия выполнены."),
                (spec, plan, patches) -> new Report(true, "Блокирующих замечаний нет."));
    }
}
