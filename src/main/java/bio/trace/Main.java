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
import java.net.InetAddress;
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
    private static final String ROTA_CHAMADOS_JIRA = "/jira/chamados";
    private static final String IP_WEB_CHAMADOS = System.getenv("CHAMADOS_WEB_IP");

    public static void main(String[] args) throws IOException {
        System.out.println("DOMINIO: " + System.getenv("JIRA_DOMINIO"));
        System.out.println("EMAIL: " + System.getenv("JIRA_EMAIL"));
        System.out.println("TOKEN CONFIGURADO: " +
                (System.getenv("JIRA_API_TOKEN") != null &&
                        !System.getenv("JIRA_API_TOKEN").isBlank()));
        HttpServer server = HttpServer.create(new InetSocketAddress(PORTA), 0);


        server.createContext("/api/dashboard/chamados/total", Main::totalPorPeriodo);
        server.createContext("/api/dashboard/chamados", Main::chamados);
        server.createContext("/api/dashboard", Main::dashboard);
        server.createContext("/jira/sla/tempo-medio-periodo", Main::tempoMedioPeriodo);
        server.createContext("/jira/sla/empresa", Main::slaEmpresa);
        server.createContext("/jira/sla/aderencia", Main::slaAderencia);
        server.createContext("/jira/sla/tempo-medio-por-hospital", Main::tempoMedioPorHospital);
        server.createContext("/jira/rechamada", Main::rechamada);
        server.createContext("/api/dashboard/equipe/em-andamento", Main::emAndamentoEquipe);
        server.createContext("/api/dashboard/equipe", Main::desempenhoEquipe);
        server.createContext("/api/dashboard/equipe/dia", Main::desempenhoEquipe);
        server.createContext(ROTA_CHAMADOS_JIRA, Main::chamadosEficiencia);
        server.createContext(
                "/api/dashboard/chamados/abertos",
                Main::totalAbertosPorPeriodo
        );
        server.createContext("/api/dashboard/chamados/concluidos", Main::totalConcluidosPorPeriodo);
        server.createContext("/api/dashboard/chamados/pendentes", Main::totalPendentesPorPeriodo);
        server.createContext("/api/dashboard/chamados/em-andamento", Main::totalEmAndamentoPorPeriodo);
        server.createContext("/api/dashboard/chamados/por-hospital", Main::chamadosPorHospital);
        server.createContext("/", Main::indice);

        server.start();
        System.out.println("Servidor rodando em http://localhost:" + PORTA);
        System.out.println("Rotas:");
        System.out.println("  POST /api/dashboard/chamados");
        System.out.println("  GET  /api/dashboard/chamados/total?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard/chamados/concluidos?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard/chamados/abertos?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard/chamados/pendentes?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard/chamados/em-andamento?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard/chamados/por-hospital?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /api/dashboard?responsavel=Nome&inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  /jira/sla/tempo-medio-periodo?inicio=YYYY-MM-DD&fim=YYYY-MM-DD[&sla=MIN]");
        System.out.println("  GET  /jira/sla/empresa[?sla=MIN]");
        System.out.println("  GET  /jira/sla/aderencia?inicio=YYYY-MM-DD&fim=YYYY-MM-DD[&sla=MIN]");
        System.out.println("  GET  /jira/sla/tempo-medio-por-hospital?inicio=YYYY-MM-DD&fim=YYYY-MM-DD&sla=60");
        System.out.println("  GET  /jira/rechamada?dias=7&minSegundos=60");
        System.out.println("  GET  /api/dashboard/equipe/em-andamento[?sla=MIN]");
        System.out.println("  GET  /api/dashboard/equipe?periodo=hoje|ontem|semanal[&sla=MIN]");
        System.out.println("  GET  /api/dashboard/equipe?inicio=YYYY-MM-DD&fim=YYYY-MM-DD[&sla=MIN]");
        System.out.println("  GET  /api/dashboard/equipe/em-andamento");
        System.out.println("  GET  /api/dashboard/equipe?periodo=hoje|ontem|semanal");
        System.out.println("  GET  /api/dashboard/equipe?inicio=YYYY-MM-DD&fim=YYYY-MM-DD");
        System.out.println("  GET  " + ROTA_CHAMADOS_JIRA);
    }

    private static void chamadosEficiencia(HttpExchange exchange) throws IOException {
        try {
            if (!ROTA_CHAMADOS_JIRA.equals(exchange.getRequestURI().getRawPath())) {
                enviarJson(exchange, 404, "{\"erro\":\"Rota de chamados não encontrada.\"}");
                return;
            }

            InetAddress origem = exchange.getRemoteAddress().getAddress();
            boolean acessoPermitido = IP_WEB_CHAMADOS == null || IP_WEB_CHAMADOS.isBlank()
                    ? origem.isLoopbackAddress()
                    : origem.getHostAddress().equals(IP_WEB_CHAMADOS.trim());
            if (!acessoPermitido) {
                enviarJson(exchange, 403, "{\"erro\":\"Origem não autorizada.\"}");
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                metodoNaoPermitido(exchange);
                return;
            }

            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            JsonObject resultado = new JsonObject();
            try {
                resultado.add("funcionarios", JIRA.buscarFuncionariosComChamados());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                enviarJson(exchange, 503, "{\"erro\":\"Consulta interrompida.\"}");
                return;
            } catch (IOException | RuntimeException e) {
                e.printStackTrace();

                System.err.println("Falha ao consultar a eficiência no Jira: " + e.getClass().getSimpleName());
                enviarJson(exchange, 502, "{\"erro\":\"Não foi possível consultar os chamados no Jira.\"}");
                return;
            }
            enviarJson(exchange, 200, resultado.toString());
        } finally {
            exchange.close();
        }
    }

    /** GET / — health check com a lista de rotas disponíveis. */
    private static void indice(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            String caminho = exchange.getRequestURI().getPath();
            if (caminho != null && !caminho.equals("/") && !caminho.isEmpty()) {
                enviarJson(exchange, 404, "{\"erro\":\"Rota não encontrada: " + caminho + "\"}");
                return;
            }

            JsonObject json = new JsonObject();
            json.addProperty("servico", "backend-chamados");
            json.addProperty("status", "ok");

            JsonElement rotas = JsonParser.parseString("""
                    [
                      {"metodo":"POST","path":"/api/dashboard/chamados","body":{"responsavel":"Nome"}},
                      {"metodo":"GET","path":"/api/dashboard/chamados/total","params":["inicio","fim"]},
                      {"metodo":"GET","path":"/api/dashboard/chamados/concluidos","params":["inicio","fim"]},
                      {"metodo":"GET","path":"/api/dashboard/chamados/abertos","params":["inicio","fim"]},
                      {"metodo":"GET","path":"/api/dashboard/chamados/pendentes","params":["inicio","fim"]},
                      {"metodo":"GET","path":"/api/dashboard/chamados/em-andamento","params":["inicio","fim"]},
                      {"metodo":"GET","path":"/api/dashboard/chamados/por-hospital","params":["inicio","fim"]},
                      {"metodo":"GET","path":"/api/dashboard","params":["responsavel","inicio","fim"]},
                      {"metodo":"GET","path":"/jira/sla/tempo-medio-periodo","params":["inicio","fim","sla"],"opcional":"sla"},
                      {"metodo":"GET","path":"/jira/sla/empresa","params":["sla"],"opcional":"sla"},
                      {"metodo":"GET","path":"/jira/sla/aderencia","params":["inicio","fim","sla"],"opcional":"sla"},
                      {"metodo":"GET","path":"/jira/sla/tempo-medio-por-hospital","params":["inicio","fim","sla"],"default":"sla=60"},
                      {"metodo":"GET","path":"/jira/rechamada","params":["dias"],"default":"7"},
                      {"metodo":"GET","path":"/api/dashboard/equipe/em-andamento","params":["sla"],"opcional":"sla"},
                      {"metodo":"GET","path":"/api/dashboard/equipe","params":["periodo","sla"],"default":"periodo=hoje","opcoes":["hoje","ontem","semanal"],"opcional":"sla"},
                      {"metodo":"GET","path":"/api/dashboard/equipe","params":["inicio","fim","sla"],"opcional":"sla"},
                      {"metodo":"GET","path":"/api/dashboard/equipe/dia","params":["data","sla"],"default":"data=hoje","opcional":"sla"}
                    ]
                    """);
            json.add("rotas", rotas);

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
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

    /** SLA opcional enviado pelo frontend; null mantém o cálculo padrão. */
    private static Integer slaOpcional(Map<String, String> params) {
        String valor = params.get("sla");
        if (valor == null || valor.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(valor.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("SLA inválido: " + valor);
        }
    }

    private static void metodoNaoPermitido(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(405, -1);
    }

    /**
     * Despacha /api/dashboard/chamados por método HTTP:
     * GET  -> quantidades por período
     * POST -> chamados por responsável
     */
    private static void chamados(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        String metodo = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(metodo)) {
            quantidadesPorPeriodo(exchange);
        } else if ("POST".equalsIgnoreCase(metodo)) {
            chamadosPorResponsavel(exchange);
        } else {
            metodoNaoPermitido(exchange);
            exchange.close();
        }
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

    private static void totalConcluidosPorPeriodo(HttpExchange exchange) throws IOException {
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
            json.addProperty("totalChamados", JIRA.buscarQuantidadeConcluidos(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    private static void quantidadesPorPeriodo(HttpExchange exchange) throws IOException {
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
            json.addProperty("totalChamadosConcluidos", JIRA.buscarQuantidadeConcluidos(inicio, fim));
            json.addProperty("totalChamadosAbertos",JIRA.buscarQuantidadeAbertos(inicio, fim));
            json.addProperty("totalChamadosEmAndamento", JIRA.buscarQuantidadeEmAndamento(inicio, fim));
            json.addProperty("totalChamadosPendentes", JIRA.buscarQuantidadePendente(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /**
     * GET /api/dashboard/chamados/por-hospital?inicio=YYYY-MM-DD&fim=YYYY-MM-DD
     * Cruza o aparelho de cada chamado do Jira com a alocação no banco do BioTrace.
     */
    private static void chamadosPorHospital(HttpExchange exchange) throws IOException {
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
            LocalDate inicio = LocalDate.parse(inicioParam);
            LocalDate fim = LocalDate.parse(fimParam);

            enviarJson(exchange, 200, GSON.toJson(
                    JIRA.distribuirChamadosPorHospital(inicio, fim)));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    private static void totalAbertosPorPeriodo(HttpExchange exchange) throws IOException {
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
            json.addProperty("totalChamados", JIRA.buscarQuantidadeAbertos(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /** GET /api/dashboard/chamados/pendentes?inicio=YYYY-MM-DD&fim=YYYY-MM-DD */
    private static void totalPendentesPorPeriodo(HttpExchange exchange) throws IOException {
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
            LocalDate inicio = LocalDate.parse(inicioParam);
            LocalDate fim = LocalDate.parse(fimParam);

            JsonObject json = new JsonObject();
            json.addProperty("inicio", inicio.toString());
            json.addProperty("fim", fim.toString());
            json.addProperty("totalChamados", JIRA.buscarQuantidadePendente(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /** GET /api/dashboard/chamados/em-andamento?inicio=YYYY-MM-DD&fim=YYYY-MM-DD */
    private static void totalEmAndamentoPorPeriodo(HttpExchange exchange) throws IOException {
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
            LocalDate inicio = LocalDate.parse(inicioParam);
            LocalDate fim = LocalDate.parse(fimParam);

            JsonObject json = new JsonObject();
            json.addProperty("inicio", inicio.toString());
            json.addProperty("fim", fim.toString());
            json.addProperty("totalChamados", JIRA.buscarQuantidadeEmAndamento(inicio, fim));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    private static void slaAderencia(HttpExchange exchange) throws IOException {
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

            Integer sla = slaOpcional(params);

            JsonObject json = new JsonObject();
            json.addProperty("inicio", inicio.toString());
            json.addProperty("fim", fim.toString());
            json.addProperty("aderenciaSla", JIRA.buscarAderenciaSla(inicio, fim, sla));
            json.addProperty("qtdAderentes", JIRA.buscarQtdAderenciaSla(inicio, fim, sla));
            json.addProperty("qtdAtrasos", JIRA.buscarQtdNaoAderenciaSla(inicio, fim, sla));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /** GET /api/dashboard/equipe/em-andamento — quem está atendendo onde agora. */
    private static void emAndamentoEquipe(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }
            Map<String, String> params = queryParams(exchange.getRequestURI().getRawQuery());
            enviarJson(exchange, 200, GSON.toJson(
                    JIRA.buscarEmAndamentoEquipe(slaOpcional(params))));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /**
     * GET /api/dashboard/equipe?periodo=hoje|ontem|semanal
     * GET /api/dashboard/equipe?inicio=YYYY-MM-DD&fim=YYYY-MM-DD
     * GET /api/dashboard/equipe/dia?data=YYYY-MM-DD (compatibilidade)
     */
    private static void desempenhoEquipe(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            Map<String, String> params = queryParams(exchange.getRequestURI().getRawQuery());
            LocalDate hoje = LocalDate.now();
            String caminho = exchange.getRequestURI().getPath();
            LocalDate inicio;
            LocalDate fim;

            if (caminho != null && caminho.endsWith("/dia")) {
                inicio = fim = LocalDate.parse(
                        params.getOrDefault("data", hoje.toString()));
            } else if (params.containsKey("inicio") || params.containsKey("fim")) {
                if (!params.containsKey("inicio") || !params.containsKey("fim")) {
                    throw new IllegalArgumentException("Informe inicio e fim.");
                }
                inicio = LocalDate.parse(params.get("inicio"));
                fim = LocalDate.parse(params.get("fim"));
            } else {
                String periodo = params.getOrDefault("periodo", "hoje");
                if ("hoje".equalsIgnoreCase(periodo)) {
                    inicio = fim = hoje;
                } else if ("ontem".equalsIgnoreCase(periodo)) {
                    inicio = fim = hoje.minusDays(1);
                } else if ("semanal".equalsIgnoreCase(periodo)) {
                    inicio = hoje.minusDays(6);
                    fim = hoje;
                } else {
                    throw new IllegalArgumentException(
                            "periodo inválido: use hoje, ontem ou semanal.");
                }
            }

            enviarJson(exchange, 200,
                    GSON.toJson(JIRA.buscarDesempenhoEquipe(
                            inicio, fim, slaOpcional(params))));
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

//    private static void tempoMedio(HttpExchange exchange) throws IOException {
//        if (!preparar(exchange)) return;
//
//        try {
//            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
//                metodoNaoPermitido(exchange);
//                return;
//            }
//
//            JsonObject json = new JsonObject();
//            json.addProperty("tempoMedioMinutos",
//                    JIRA.calcularTempoMedioAtendimentoTotal());
//            enviarJson(exchange, 200, GSON.toJson(json));
//        } catch (Exception e) {
//            enviarErro(exchange, e);
//        } finally {
//            exchange.close();
//        }
//    }

    private static void tempoMedioPeriodo(HttpExchange exchange) throws IOException {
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
            json.addProperty("tempoMedioPeriodo", JIRA.calcularTempoMedioAtendimentoPeriodo(inicio, fim));
            json.addProperty("desvioSla", JIRA.calcularDesvioSla(
                    inicio, fim, slaOpcional(params)));

            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /**
     * GET /jira/sla/tempo-medio-por-hospital?inicio=YYYY-MM-DD&fim=YYYY-MM-DD&sla=60
     * SLA do fabricante default: 60 minutos (valor usado no painel).
     */
    private static void tempoMedioPorHospital(HttpExchange exchange) throws IOException {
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
            LocalDate inicio = LocalDate.parse(inicioParam);
            LocalDate fim = LocalDate.parse(fimParam);
            int sla = params.containsKey("sla")
                    ? Integer.parseInt(params.get("sla"))
                    : 60;

            enviarJson(exchange, 200, GSON.toJson(
                    JIRA.compararTempoMedioSlaPorHospital(inicio, fim, sla)));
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

            Map<String, String> params = queryParams(exchange.getRequestURI().getRawQuery());
            Integer sla = slaOpcional(params);

            JsonObject json = new JsonObject();
            json.addProperty("slaMinutos", sla == null
                    ? JIRA.calcularSlaEmpresa() : sla.doubleValue());
            enviarJson(exchange, 200, GSON.toJson(json));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }

    /**
     * GET /jira/rechamada?dias=7&minSegundos=60 — mesmo aparelho, mesmo tipo,
     * criada até 7 dias depois da anterior, desde que distante pelo menos 60 s.
     */
    private static void rechamada(HttpExchange exchange) throws IOException {
        if (!preparar(exchange)) return;

        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                metodoNaoPermitido(exchange);
                return;
            }

            Map<String, String> params = queryParams(exchange.getRequestURI().getRawQuery());
            int dias = params.containsKey("dias")
                    ? Integer.parseInt(params.get("dias"))
                    : 7;
            int minSegundos = params.containsKey("minSegundos")
                    ? Integer.parseInt(params.get("minSegundos"))
                    : 60;

            enviarJson(exchange, 200,
                    GSON.toJson(JIRA.calcularTaxaRechamada(dias, minSegundos)));
        } catch (Exception e) {
            enviarErro(exchange, e);
        } finally {
            exchange.close();
        }
    }
}
