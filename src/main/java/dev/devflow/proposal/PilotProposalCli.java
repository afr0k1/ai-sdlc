package dev.devflow.proposal;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.model.ChatModel;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

public final class PilotProposalCli {
    private PilotProposalCli() {}

    public static boolean rendering(String[] args) {
        return Arrays.asList(args).contains("--pilot-render");
    }

    public static void propose(String[] args, ChatModel model, String localModelUrl) {
        var options = readOptions(args, "--pilot-propose", Set.of("base-commit", "source", "task", "out"), true);
        requireLoopback(localModelUrl);
        try {
            var proposal = new PilotDeveloper(model).propose(options.get("base-commit"),
                    read(options.get("source"), 25_000), options.get("task"));
            Files.writeString(Path.of(options.get("out")), JsonMapper.builder().build().writeValueAsString(proposal) + "\n",
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Cannot read the fixture or create a new proposal file", invalid);
        }
    }

    public static int render(String[] args) {
        try {
            var options = readOptions(args, "--pilot-render", Set.of("base-commit", "source", "proposal"), false);
            var json = JsonMapper.builder().build();
            var proposal = json.readValue(read(options.get("proposal"), 4096), PilotEdit.Proposal.class);
            System.out.print(PilotEdit.render(read(options.get("source"), 25_000),
                    options.get("base-commit"), proposal));
            return 0;
        } catch (JacksonException invalidData) {
            System.err.println("DevFlow pilot: invalid proposal");
        } catch (IOException invalidFile) {
            System.err.println("DevFlow pilot: could not read an input file as UTF-8");
        } catch (IllegalArgumentException invalid) {
            System.err.println("DevFlow pilot: " + invalid.getMessage());
        }
        return 2;
    }

    static void requireLoopback(String localModelUrl) {
        URI endpoint = null;
        if (localModelUrl != null) {
            try {
                endpoint = new URI(localModelUrl);
            } catch (java.net.URISyntaxException invalid) {
                // Refuse malformed URLs without exposing the supplied value.
            }
        }
        if (endpoint == null || !"http".equals(endpoint.getScheme()) || endpoint.getUserInfo() != null
                || !Set.of("127.0.0.1", "[::1]").contains(endpoint.getHost() == null ? "" : endpoint.getHost())
                || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                || !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/"))
                || endpoint.getQuery() != null || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("The pilot developer requires an explicit HTTP loopback Ollama URL");
        }
    }

    static Map<String, String> readOptions(String[] args, String mode, Set<String> required,
                                                    boolean allowLoopbackConfig) {
        Map<String, String> options = new HashMap<>();
        boolean seen = false;
        for (String arg : args) {
            if (arg.equals(mode) && !seen) {
                seen = true;
                continue;
            }
            int equals = arg.indexOf('=');
            if (!arg.startsWith("--") || equals < 3 || equals == arg.length() - 1
                    || options.putIfAbsent(arg.substring(2, equals), arg.substring(equals + 1)) != null) {
                throw new IllegalArgumentException("Expected unique --option=value arguments");
            }
        }
        if (allowLoopbackConfig) {
            options.remove("spring.ai.ollama.base-url");
        }
        if (!seen || !options.keySet().equals(required)) {
            throw new IllegalArgumentException("Unexpected arguments for " + mode);
        }
        return options;
    }

    static String read(String path, int maxBytes) throws IOException {
        try (var input = Files.newInputStream(Path.of(path))) {
            byte[] data = input.readNBytes(maxBytes + 1);
            if (data.length > maxBytes) {
                throw new IllegalArgumentException("Pilot input exceeds its size limit");
            }
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
        }
    }
}
