package bio.trace;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

public class Main {

    private static final int PORTA = porta();

    private static int porta() {
        String valor = System.getenv("PORTA");
        if (valor == null || valor.isBlank()) {
            return 8080;
        }
        try {
            return Integer.parseInt(valor.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("PORTA inválida: " + valor);
        }
    }
    private static final Gson GSON = new Gson();
    private static final JiraClient JIRA = new JiraClient();

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORTA), 0);

        // IMPORTANTE: registrar todas as rotas ANTES de dar start().
        // O HttpServer escolhe sempre o caminho de maior prefixo, então
        // /api/dashboard/chamados/total não é engolido por /api/dashboard/chamados.
        server.createContext("/api/dashboard/chamados/total", Main::totalPorPeriodo);
        server.createContext("/api/dashboard/chamados", Main::chamadosPorResponsavel);
        server.createContext("/api/dashboard", Main::dashboard);
        server.createContext("/jira/sla/tempo-medio", Main::tempoMedio);
        server.createContext("/jira/sla/empresa", Main::slaEmpresa);

        server.start();
        System.out.println("Servidor rodando em http://localhost:" + PORTA);
        System.out.println("Rotas:");
        System.out.println("  POST /api/dashboard/chamados");
        System.out.println("  GET  /api/dashboard/chamados/total?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard?responsavel=Nome&inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /jira/sla/tempo-medio");
        System.out.println("  GET  /jira/sla/empresa");
    }

    /** Configura CORS, responde ao preflight OPTIONS e devolve false se a requisição já foi encerrada. */
    private static boolean preparar(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");

        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return false;
        }
        return true;
    }

    private static void enviarJson(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void enviarErro(HttpExchange exchange, Exception e) throws IOException {
        e.printStackTrace();
        String mensagem = e.getMessage() == null
                ? e.getClass().getSimpleName()
                : e.getMessage();

        JsonObject erro = new JsonObject();
        erro.addProperty("erro", mensagem);
        enviarJson(exchange, 500, GSON.toJson(erro));
    }

    private static Map<String, String> queryParams(String query) {
        Map<String, String> parametros = new HashMap<>();
        if (query == null || query.isBlank()) {
            return parametros;
        }
        for (String parte : query.split("&")) {
            String[] par = parte.split("=", 2);
            if (par.length == 2) {
                parametros.put(par[0], URLDecoder.decode(par[1], StandardCharsets.UTF_8));
            }
        }
        return parametros;
    }

    private static void metodoNaoPermitido(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(405, -1);
    }

    /** POST /api/dashboard/chamados  body: {"responsavel": "Nome"} */
    private static void chamadosPorResponsavel(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            String corpo = new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonElement elemento = JsonParser.parseString(corpo);
            if (!elemento.isJsonObject()) {
                throw new IllegalArgumentException("Body inválido. Envie: {\"responsavel\": \"Nome\"}");
            }
            JsonObject recebido = elemento.getAsJsonObject();
            String responsavel = recebido.has("responsavel")
                    ? recebido.get("responsavel").getAsString()
                    : "";

            System.out.println("Buscando chamados de '" + responsavel + "' no Jira...");
            enviarJson(exchange, 200, JIRA.buscarChamadosPorResponsavel(responsavel));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /** GET /api/dashboard/chamados/total?inicio=2026-10-25&fim=2026-10-25 */
    private static void totalPorPeriodo(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            Map<String, String> params = queryParams(exchange.getRequestURI().getRawQuery());
            String inicioParam = params.get("inicio");
            String fimParam = params.get("fim");

            if (inicioParam == null || fimParam == null) {
                enviarErro(exchange, new IllegalArgumentException(
                        "Os parâmetros inicio e fim são obrigatórios."
                ));
                return;
            }
            LocalDate inicio = LocalDate.parse(params.get("inicio"));
            LocalDate fim = LocalDate.parse(params.get("fim"));

            JsonObject json = new JsonObject();
            json.addProperty("inicio", inicio.toString());
            json.addProperty("fim", fim.toString());
            json.addProperty("totalChamados", JIRA.buscarTotalChamadosPorPeriodo(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /**
     * GET /api/dashboard?responsavel=Nome&inicio=...&fim=...
     * Devolve os mesmos dados da rota de chamados + o accountId e o total do período.
     */
    private static void dashboard(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            Map<String, String> params = queryParams(exchange.getRequestURI().getRawQuery());
            String responsavel = params.getOrDefault("responsavel", "Eduardo Guaglioni Lupianez");
            LocalDate inicio = params.containsKey("inicio")
                    ? LocalDate.parse(params.get("inicio"))
                    : LocalDate.of(2026, 10, 25);
            LocalDate fim = params.containsKey("fim")
                    ? LocalDate.parse(params.get("fim"))
                    : inicio;

            JsonObject resultado = new JsonObject();
            resultado.addProperty("responsavel", responsavel);
            resultado.add("accountId",
                    new JsonPrimitive(JIRA.buscarAccountIdPorNome(responsavel)));

            JsonObject detalhes = JsonParser.parseString(
                    JIRA.buscarChamadosPorResponsavel(responsavel)).getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : detalhes.entrySet()) {
                resultado.add(entry.getKey(), entry.getValue());
            }

            resultado.addProperty("totalChamadosPeriodo",
                    JIRA.buscarTotalChamadosPorPeriodo(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(resultado));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /** GET /jira/sla/tempo-medio */
    private static void tempoMedio(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            JsonObject json = new JsonObject();
            json.addProperty("tempoMedioMinutos",
                    JIRA.calcularTempoMedioAtendimentoTotal());
            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /** GET /jira/sla/empresa */
    private static void slaEmpresa(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            JsonObject json = new JsonObject();
            json.addProperty("slaMinutos", JIRA.calcularSlaEmpresa());
            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }
}
