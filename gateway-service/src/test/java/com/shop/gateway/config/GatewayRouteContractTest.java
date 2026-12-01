package com.shop.gateway.config;

import com.shop.gateway.constant.ServiceRoute;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

class GatewayRouteContractTest {

    private static final int MIN_CONTROLLER_PREFIXES = 30;
    private static final String INTERNAL_PREFIX = "/internal/";
    private static final String API_PATHS_SOURCE = "utils/common-core/src/main/java/com/shop/common/core/constants/ApiPaths.java";
    private static final String API_PATHS_CLASS_PREFIX = "ApiPaths.";
    private static final Pattern CONTROLLER = Pattern.compile("(?m)^@(RestController|Controller)\\b");
    private static final Pattern TYPE_DECLARATION = Pattern.compile("(?m)^(public\\s+)?(final\\s+)?(class|interface)\\s");
    private static final Pattern MAPPING = Pattern.compile("@(?:Request|Get|Post|Put|Patch|Delete)Mapping\\(([^)]*)\\)");
    private static final Pattern CONSTANT = Pattern.compile("public static final String (\\w+) = ([^;]+);");

    enum SecurityClass { PUBLIC, AUTHENTICATED, ADMIN }

    record ControllerPrefix(String prefix, String module, String file) {

        String matchPath() {
            final int brace = prefix.indexOf('{');
            final String base = brace < 0 ? prefix : prefix.substring(0, brace);
            return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        }

        boolean internal() {
            return prefix.startsWith(INTERNAL_PREFIX);
        }
    }

    private static final Map<String, SecurityClass> EXPECTED = Map.ofEntries(
            entry("/api/v1/auth", SecurityClass.PUBLIC),
            entry("/api/v1/brands", SecurityClass.PUBLIC),
            entry("/api/v1/categories", SecurityClass.PUBLIC),
            entry("/api/v1/medias", SecurityClass.PUBLIC),
            entry("/api/v1/products", SecurityClass.PUBLIC),
            entry("/api/v1/products/{productId}/variants", SecurityClass.PUBLIC),
            entry("/api/v1/ratings", SecurityClass.PUBLIC),
            entry("/api/v1/search", SecurityClass.PUBLIC),
            entry("/api/v1/webhooks/payments", SecurityClass.PUBLIC),
            entry("/api/v1/webhooks/shipping", SecurityClass.PUBLIC),
            entry("/api/v1/backoffice/brands", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/categories", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/medias", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/notifications", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/payments", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/products", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/products/{productId}/variants", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/promotions", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/ratings", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/returns", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/search", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/shipments", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/tax-classes", SecurityClass.ADMIN),
            entry("/api/v1/backoffice/tax-rates", SecurityClass.ADMIN),
            entry("/api/v1/carts", SecurityClass.AUTHENTICATED),
            entry("/api/v1/favourites", SecurityClass.AUTHENTICATED),
            entry("/api/v1/inventory", SecurityClass.AUTHENTICATED),
            entry("/api/v1/orders", SecurityClass.AUTHENTICATED),
            entry("/api/v1/payments", SecurityClass.AUTHENTICATED),
            entry("/api/v1/promotions", SecurityClass.AUTHENTICATED),
            entry("/api/v1/roles", SecurityClass.AUTHENTICATED),
            entry("/api/v1/tax/calculate", SecurityClass.AUTHENTICATED),
            entry("/api/v1/users", SecurityClass.AUTHENTICATED),
            entry("/api/v1/users/me/addresses", SecurityClass.AUTHENTICATED));

    @Test
    void scannerFindsTheControllerInventory() throws IOException {
        assertThat(scanned().size()).isGreaterThanOrEqualTo(MIN_CONTROLLER_PREFIXES);
    }

    @Test
    void everyControllerPrefixHasAGatewayRoute() throws IOException {
        final List<String> uncovered = scanned().stream()
                .filter(controller -> !controller.internal())
                .filter(controller -> routeFor(controller.matchPath()).isEmpty())
                .map(controller -> controller.prefix() + " in " + controller.file())
                .toList();

        assertThat(uncovered).isEmpty();
    }

    @Test
    void everyControllerPrefixHasExpectedSecurityClass() throws IOException {
        final List<String> publicEndpoints = publicEndpoints();
        final Map<String, SecurityClass> actual = new TreeMap<>();
        for (final ControllerPrefix controller : scanned()) {
            if (controller.internal()) {
                continue;
            }
            final ServiceRoute route = routeFor(controller.matchPath())
                    .orElseThrow(() -> new AssertionError("no gateway route for " + controller.prefix()));
            actual.put(controller.prefix(), securityClassOf(route, controller.matchPath(), publicEndpoints));
        }

        assertThat(actual).containsExactlyInAnyOrderEntriesOf(EXPECTED);
    }

    @Test
    void routeOwnerMatchesControllerModule() throws IOException {
        for (final ControllerPrefix controller : scanned()) {
            if (controller.internal()) {
                continue;
            }
            final ServiceRoute route = routeFor(controller.matchPath())
                    .orElseThrow(() -> new AssertionError("no gateway route for " + controller.prefix()));
            assertThat(route.serviceName()).as(controller.file()).isEqualTo(controller.module());
        }
    }

    @Test
    void internalPrefixesAreNotRoutedThroughTheGateway() throws IOException {
        final List<String> internal = scanned().stream()
                .filter(ControllerPrefix::internal)
                .map(ControllerPrefix::prefix)
                .distinct()
                .toList();

        assertThat(internal).containsExactlyInAnyOrder(
                "/internal/inventory/reservations",
                "/internal/products/media-references");
        assertThat(internal).allSatisfy(prefix -> assertThat(routeFor(prefix)).isEmpty());
    }

    private static List<ControllerPrefix> scanned() throws IOException {
        return scanControllers(repositoryRoot());
    }

    private static Path repositoryRoot() {
        final Path working = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        return Files.isRegularFile(working.resolve(API_PATHS_SOURCE)) ? working : working.getParent();
    }

    private static List<ControllerPrefix> scanControllers(final Path root) throws IOException {
        final Map<String, String> constants = rawConstants(root);
        final List<ControllerPrefix> found = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (final Path module : modules.filter(Files::isDirectory).sorted().toList()) {
                final Path sources = module.resolve("src/main/java");
                if (!Files.isDirectory(sources)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(sources)) {
                    for (final Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                        final String source = Files.readString(file, StandardCharsets.UTF_8);
                        if (!CONTROLLER.matcher(source).find()) {
                            continue;
                        }
                        for (final String prefix : prefixesOf(source, constants)) {
                            found.add(new ControllerPrefix(prefix, module.getFileName().toString(),
                                    root.relativize(file).toString()));
                        }
                    }
                }
            }
        }
        return found;
    }

    private static Map<String, String> rawConstants(final Path root) throws IOException {
        final Map<String, String> raw = new HashMap<>();
        final Matcher matcher = CONSTANT.matcher(Files.readString(root.resolve(API_PATHS_SOURCE), StandardCharsets.UTF_8));
        while (matcher.find()) {
            raw.put(matcher.group(1), matcher.group(2).trim());
        }
        return raw;
    }

    private static List<String> prefixesOf(final String source, final Map<String, String> constants) {
        final Matcher declaration = TYPE_DECLARATION.matcher(source);
        final int typeStart = declaration.find() ? declaration.start() : source.length();
        final Matcher classLevel = MAPPING.matcher(source.substring(0, typeStart));
        String classArguments = null;
        while (classLevel.find()) {
            classArguments = classLevel.group(1);
        }
        if (classArguments != null) {
            return List.of(evaluate(mappingValue(classArguments), constants));
        }
        final List<String> prefixes = new ArrayList<>();
        final Matcher methodLevel = MAPPING.matcher(source.substring(typeStart));
        while (methodLevel.find()) {
            final String value = mappingValue(methodLevel.group(1));
            if (!value.isEmpty()) {
                prefixes.add(evaluate(value, constants));
            }
        }
        return prefixes;
    }

    private static String mappingValue(final String arguments) {
        final String first = arguments.split(",")[0].trim();
        if (first.isEmpty()) {
            return "";
        }
        final int equals = first.indexOf('=');
        if (equals < 0) {
            return first;
        }
        final String key = first.substring(0, equals).trim();
        return key.equals("value") || key.equals("path") ? first.substring(equals + 1).trim() : "";
    }

    private static String evaluate(final String expression, final Map<String, String> constants) {
        final StringBuilder value = new StringBuilder();
        for (final String term : expression.split("\\+")) {
            final String token = term.trim();
            if (token.length() >= 2 && token.startsWith("\"") && token.endsWith("\"")) {
                value.append(token, 1, token.length() - 1);
            } else {
                final String name = token.startsWith(API_PATHS_CLASS_PREFIX)
                        ? token.substring(API_PATHS_CLASS_PREFIX.length())
                        : token;
                final String definition = constants.get(name);
                if (definition == null) {
                    throw new AssertionError("Unresolvable controller mapping expression: " + expression);
                }
                value.append(evaluate(definition, constants));
            }
        }
        return value.toString();
    }

    private static Optional<ServiceRoute> routeFor(final String matchPath) {
        return Arrays.stream(ServiceRoute.values())
                .filter(route -> matchPath.equals(route.prefix()) || matchPath.startsWith(route.prefix() + "/"))
                .findFirst();
    }

    private static SecurityClass securityClassOf(final ServiceRoute route, final String matchPath,
                                                 final List<String> publicEndpoints) {
        if (route.backoffice()) {
            return SecurityClass.ADMIN;
        }
        for (final String endpoint : publicEndpoints) {
            if (endpoint.endsWith("/**")) {
                final String base = endpoint.substring(0, endpoint.length() - 3);
                if (matchPath.equals(base) || matchPath.startsWith(base + "/")) {
                    return SecurityClass.PUBLIC;
                }
            } else if (matchPath.equals(endpoint)) {
                return SecurityClass.PUBLIC;
            }
        }
        return SecurityClass.AUTHENTICATED;
    }

    @SuppressWarnings("unchecked")
    private static List<String> publicEndpoints() throws IOException {
        try (InputStream in = GatewayRouteContractTest.class.getClassLoader().getResourceAsStream("application.yml")) {
            final Map<String, Object> root = new Yaml().load(in);
            final Map<String, Object> gateway = (Map<String, Object>) root.get("gateway");
            return (List<String>) gateway.get("public-endpoints");
        }
    }
}
