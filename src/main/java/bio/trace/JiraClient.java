package bio.trace;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JiraClient {

    private static final String JIRA_DOMINIO = env("JIRA_DOMINIO");
    private static final String JIRA_EMAIL = env("JIRA_EMAIL");
    private static final String JIRA_API_TOKEN = env("JIRA_API_TOKEN");

    private static String env(String nome) {
        String valor = System.getenv(nome);
        if (valor == null || valor.isBlank()) {
            throw new IllegalStateException("Variável de ambiente não configurada: " + nome);
        }
        return valor.trim();
    }

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final Gson gson = new Gson();

    private final String authorization = "Basic " + Base64.getEncoder()
            .encodeToString((JIRA_EMAIL + ":" + JIRA_API_TOKEN)
                    .getBytes(StandardCharsets.UTF_8));

    /**
     * Busca todas as issues de uma JQL usando o endpoint atual do Jira
     * (/rest/api/3/search/jql, via POST) e seguindo a paginação por nextPageToken.
     */
    private JsonArray buscarIssues(String jql, String camposSeparadosPorVirgula)
            throws IOException, InterruptedException {

        JsonArray issues = new JsonArray();
        String nextPageToken = null;

        while (true) {
            JsonObject corpo = new JsonObject();
            corpo.addProperty("jql", jql);
            corpo.addProperty("maxResults", 100);

            JsonArray campos = new JsonArray();
            if (camposSeparadosPorVirgula != null && !camposSeparadosPorVirgula.isBlank()) {
                for (String campo : camposSeparadosPorVirgula.split(",")) {
                    campos.add(campo.trim());
                }
            }
            corpo.add("fields", campos);

            if (nextPageToken != null) {
                corpo.addProperty("nextPageToken", nextPageToken);
            }

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(JIRA_DOMINIO + "/rest/api/3/search/jql"))
                    .header("Authorization", authorization)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(corpo.toString()))
                    .timeout(Duration.ofSeconds(30))
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                throw new RuntimeException("Erro ao consultar Jira: HTTP "
                        + response.statusCode() + " - " + response.body());
            }

            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();

            JsonArray pagina = json.getAsJsonArray("issues");
            if (pagina != null) {
                pagina.forEach(issues::add);
            }

            JsonElement ultimaPagina = json.get("isLast");
            JsonElement token = json.get("nextPageToken");
            if ((ultimaPagina != null && ultimaPagina.getAsBoolean())
                    || token == null || token.isJsonNull() || token.getAsString().isBlank()) {
                break;
            }
            nextPageToken = token.getAsString();
        }

        return issues;
    }

    public String buscarAccountIdPorNome(String nome) throws IOException, InterruptedException {
        if (nome == null || nome.isBlank()) {
            throw new IllegalArgumentException("Informe o nome do usuário.");
        }

        String url = JIRA_DOMINIO + "/rest/api/3/user/search?query="
                + URLEncoder.encode(nome.trim(), StandardCharsets.UTF_8);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Authorization", authorization)
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(
                request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new RuntimeException("Erro ao buscar usuário: HTTP "
                    + response.statusCode() + " - " + response.body());
        }

        JsonArray usuarios = JsonParser.parseString(response.body()).getAsJsonArray();
        for (JsonElement elemento : usuarios) {
            JsonObject usuario = elemento.getAsJsonObject();
            String nomeEncontrado = texto(usuario, "displayName");
            if (nomeEncontrado.equalsIgnoreCase(nome.trim())) {
                return texto(usuario, "accountId");
            }
        }

        throw new RuntimeException("Usuário não encontrado: " + nome);
    }

    public int buscarTotalChamadosPorPeriodo(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {

        if (inicio == null || fim == null || inicio.isAfter(fim)) {
            throw new IllegalArgumentException("Período inválido.");
        }

        String jql = "project = AEIB "
                + "AND created >= '" + inicio + "' "
                + "AND created < '" + fim.plusDays(1) + "'";

        // Só o campo "id" é necessário para contar as issues.
        return buscarIssues(jql, "id").size();
    }

    public JsonArray buscarTodosChamados() throws IOException, InterruptedException {
        String jql = "project = AEIB ORDER BY created DESC";
        JsonArray listaBruta = buscarIssues(
                jql, "summary,status,priority,created,resolutiondate");

        OffsetDateTime agora = OffsetDateTime.now();
        JsonArray chamadosLimpos = new JsonArray();

        for (JsonElement item : listaBruta) {
            chamadosLimpos.add(limparChamado(item, agora));
        }

        return chamadosLimpos;
    }

    public Double calcularTempoMedioAtendimentoTotal()
            throws IOException, InterruptedException {

        JsonArray chamados = buscarTodosChamados();
        long somaMinutos = 0;
        int quantidade = 0;

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            if (!chamado.get("aberto").getAsBoolean()) {
                somaMinutos += chamado.get("tempoMinutos").getAsLong();
                quantidade++;
            }
        }

        // Antes dividia por zero quando não havia chamados fechados -> NaN.
        return quantidade == 0 ? 0.0 : (double) somaMinutos / quantidade;
    }

    public Double calcularSlaEmpresa() throws IOException, InterruptedException {
        JsonArray chamados = buscarTodosChamados();
        if (chamados.isEmpty()) {
            return 0.0;
        }

        long somaMinutos = 0;
        int quantidade = 0;
        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            if (!chamado.get("aberto").getAsBoolean()) {
                somaMinutos += chamado.get("tempoMinutos").getAsLong();
                quantidade++;
            }
        }
        double media = quantidade == 0 ? 0.0 : (double) somaMinutos / quantidade;

        double somaDosQuadrados = 0.0;
        for (JsonElement item : chamados) {
            double diferenca = media
                    - item.getAsJsonObject().get("tempoMinutos").getAsLong();
            somaDosQuadrados += diferenca * diferenca;
        }

        return Math.sqrt(somaDosQuadrados / chamados.size()) + 10;
    }

    public String buscarChamadosPorResponsavel(String responsavel)
            throws IOException, InterruptedException {

        if (responsavel == null || responsavel.isBlank()) {
            throw new IllegalArgumentException("Informe o responsável.");
        }
        String nome = responsavel.trim();

        String accountId = buscarAccountIdPorNome(nome);
        String jql = "project = AEIB AND assignee = \"" + accountId
                + "\" ORDER BY created DESC";

        JsonArray listaBruta = buscarIssues(
                jql, "summary,status,priority,created,resolutiondate");

        OffsetDateTime agora = OffsetDateTime.now();
        JsonArray chamadosLimpos = new JsonArray();
        int abertos = 0;
        int emAlerta = 0;

        for (JsonElement item : listaBruta) {
            JsonObject chamado = limparChamado(item, agora);
            if (chamado.get("aberto").getAsBoolean()) {
                abertos++;
            }
            if (chamado.get("emAlerta").getAsBoolean()) {
                emAlerta++;
            }
            chamadosLimpos.add(chamado);
        }

        JsonObject resultadoFinal = new JsonObject();
        resultadoFinal.addProperty("responsavel", nome);
        resultadoFinal.addProperty("totalChamados", chamadosLimpos.size());
        resultadoFinal.addProperty("totalAbertos", abertos);
        resultadoFinal.addProperty("totalEmAlerta", emAlerta);
        resultadoFinal.add("chamados", chamadosLimpos);

        return gson.toJson(resultadoFinal);
    }

    private static JsonObject limparChamado(JsonElement item, OffsetDateTime agora) {
        JsonObject chamado = item.getAsJsonObject();
        JsonObject campos = chamado.getAsJsonObject("fields");

        boolean estaAberto = nuloOuAusente(campos, "resolutiondate");
        OffsetDateTime inicio = parseDataJira(texto(campos, "created"));
        OffsetDateTime fim = estaAberto
                ? agora
                : parseDataJira(texto(campos, "resolutiondate"));
        long minutos = Math.max(0, Duration.between(inicio, fim).toMinutes());

        String prioridade = !nuloOuAusente(campos, "priority")
                ? texto(campos.getAsJsonObject("priority"), "name")
                : "Sem prioridade";

        boolean alerta = estaAberto
                && (minutos > 30
                || "High".equalsIgnoreCase(prioridade)
                || "Highest".equalsIgnoreCase(prioridade));

        JsonObject objLimpo = new JsonObject();
        objLimpo.addProperty("chave", texto(chamado, "key"));
        objLimpo.addProperty("titulo", texto(campos, "summary"));
        objLimpo.addProperty("status", texto(campos.getAsJsonObject("status"), "name"));
        objLimpo.addProperty("prioridade", prioridade);
        objLimpo.addProperty("aberto", estaAberto);
        objLimpo.addProperty("emAlerta", alerta);
        objLimpo.addProperty("tempoMinutos", minutos);
        objLimpo.addProperty("tempoHoras", minutos / 60.0);
        return objLimpo;
    }

    /**
     * O Jira devolve o offset como "+0000", mas o ISO do Java exige "+00:00".
     * Normaliza também "-0330" -> "-03:30"; "Z" e "+00:00" passam direto.
     */
    private static OffsetDateTime parseDataJira(String valor) {
        String data = valor.trim();
        Matcher offset = Pattern.compile("([+-]\\d{2})(\\d{2})$").matcher(data);
        if (offset.find()) {
            data = data.substring(0, offset.start())
                    + offset.group(1) + ":" + offset.group(2);
        }
        return OffsetDateTime.parse(data);
    }

    private static boolean nuloOuAusente(JsonObject obj, String campo) {
        JsonElement valor = obj.get(campo);
        return valor == null || valor.isJsonNull();
    }

    private static String texto(JsonObject obj, String campo) {
        return nuloOuAusente(obj, campo) ? "" : obj.get(campo).getAsString();
    }
}
