package dev.devflow.evidence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Set;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

public final class EvidenceCli {
    private EvidenceCli() {}

    public static boolean requested(String[] args) {
        return Arrays.asList(args).contains("--evidence");
    }

    /** 0: evidence complete; 3: a required test did not pass; 2: invalid inputs. */
    public static int run(String[] args) {
        try {
            var options = new HashMap<String, String>();
            boolean mode = false;
            for (String arg : args) {
                if (arg.equals("--evidence") && !mode) {
                    mode = true;
                    continue;
                }
                int equals = arg.indexOf('=');
                if (!arg.startsWith("--") || equals < 3 || equals == arg.length() - 1
                        || options.putIfAbsent(arg.substring(2, equals), arg.substring(equals + 1)) != null) {
                    throw new IllegalArgumentException("Expected unique --option=value arguments");
                }
            }
            if (!mode || !options.keySet().equals(Set.of("contract", "junit", "commit"))) {
                throw new IllegalArgumentException("Use --evidence --contract=FILE --junit=FILE --commit=FULL_SHA");
            }
            var json = JsonMapper.builder().build();
            var contract = json.readValue(read(options.get("contract"), 256_000), AcceptanceEvidence.Contract.class);
            if (contract == null) {
                throw new IllegalArgumentException("Expected a JSON acceptance contract");
            }
            var report = AcceptanceEvidence.evaluate(contract, options.get("commit"),
                    read(options.get("junit"), 1_000_000));
            System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            return report.passed() ? 0 : 3;
        } catch (JacksonException invalidData) {
            System.err.println("DevFlow evidence: invalid acceptance contract or report format");
            return 2;
        } catch (IOException unreadable) {
            System.err.println("DevFlow evidence: could not read an input file as UTF-8");
            return 2;
        } catch (IllegalArgumentException invalid) {
            System.err.println("DevFlow evidence: " + invalid.getMessage());
            return 2;
        }
    }

    private static String read(String path, int maxBytes) throws IOException {
        try (var input = Files.newInputStream(Path.of(path))) {
            byte[] data = input.readNBytes(maxBytes + 1);
            if (data.length > maxBytes) {
                throw new IllegalArgumentException("Input exceeds the size limit");
            }
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
        }
    }
}
