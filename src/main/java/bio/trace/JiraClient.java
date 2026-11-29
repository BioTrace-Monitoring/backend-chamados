package bio.trace;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JiraClient {

    private static final String JIRA_DOMINIO = env("JIRA_DOMINIO");
    private static final String JIRA_EMAIL = env("JIRA_EMAIL");
    private static final String JIRA_API_TOKEN = env("JIRA_API_TOKEN");
    private static final String JIRA_PROJECT = envOuPadrao("JIRA_PROJECT", "IB");

    private static final Pattern BRACKET = Pattern.compile("\\[([^\\]]+)\\]");
    private static final Pattern TIMESTAMP_FINAL =
            Pattern.compile("\\s+-\\s+\\d{2}/\\d{2}/\\d{4}\\s+\\d{2}:\\d{2}:\\d{2}\\s*$");

    private static String env(String nome) {
        String valor = System.getenv(nome);
        if (valor == null || valor.isBlank()) {
            throw new IllegalStateException("Variável de ambiente não configurada: " + nome);
        }
        return valor.trim();
    }

    private static String envOuPadrao(String nome, String padrao) {
        String valor = System.getenv(nome);
        return valor == null || valor.isBlank() ? padrao : valor.trim();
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

        String jql = "project = " + JIRA_PROJECT + " "
                + "AND created >= '" + inicio + "' "
                + "AND created < '" + fim.plusDays(1) + "'";

        // Só o campo "id" é necessário para contar as issues.
        return buscarIssues(jql, "id").size();
    }

    public JsonArray buscarTodosChamados() throws IOException, InterruptedException {
        String jql = "project = " + JIRA_PROJECT + " ORDER BY created DESC";
        JsonArray listaBruta = buscarIssues(
                jql, "summary,status,priority,created,resolutiondate");

        OffsetDateTime agora = OffsetDateTime.now();
        JsonArray chamadosLimpos = new JsonArray();

        for (JsonElement item : listaBruta) {
            chamadosLimpos.add(limparChamado(item, agora));
        }

        return chamadosLimpos;
    }

    public JsonArray buscarTodosChamadosPeriodo(LocalDate inicio, LocalDate fim) throws IOException, InterruptedException {
        if (inicio == null || fim == null || inicio.isAfter(fim)) {
            throw new IllegalArgumentException("Período inválido.");
        }

        String jql = "project = " + JIRA_PROJECT + " "
                + "AND created >= '" + inicio + "' "
                + "AND created < '" + fim.plusDays(1) + "' "
                + "ORDER BY created DESC";

        JsonArray listaBruta = buscarIssues(
                jql, "summary,status,priority,created,resolutiondate");

        OffsetDateTime agora = OffsetDateTime.now();
        JsonArray chamadosLimpos = new JsonArray();

        for (JsonElement item : listaBruta) {
            chamadosLimpos.add(limparChamado(item, agora));
        }

        return chamadosLimpos;
    }

    /**
     * Distribui os chamados do período pelos hospitais onde os equipamentos estão alocados.
     * O código entre colchetes no título do Jira é o numero_serie da tabela equipamento.
     */
    public JsonObject distribuirChamadosPorHospital(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException, SQLException {

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        Set<String> aparelhos = new HashSet<>();
        Map<String, Integer> chamadosPorAparelho = new HashMap<>();
        int semAparelho = 0;

        for (JsonElement item : chamados) {
            String aparelho = extrairAparelho(texto(item.getAsJsonObject(), "titulo"));
            if (aparelho.isEmpty()) {
                semAparelho++;
                continue;
            }
            aparelhos.add(aparelho);
            chamadosPorAparelho.merge(aparelho, 1, Integer::sum);
        }

        Map<String, String> hospitalPorAparelho =
                new BancoClient().buscarHospitaisPorNumeroSerie(aparelhos);

        Map<String, Integer> chamadosPorHospital = new HashMap<>();
        Map<String, Set<String>> aparelhosPorHospital = new HashMap<>();
        int comHospital = 0;
        int semHospital = semAparelho;
        JsonArray aparelhosSemHospital = new JsonArray();

        for (Map.Entry<String, Integer> entrada : chamadosPorAparelho.entrySet()) {
            String aparelho = entrada.getKey();
            String hospital = hospitalPorAparelho.get(aparelho);
            int quantidade = entrada.getValue();

            if (hospital == null || hospital.isBlank()) {
                semHospital += quantidade;
                aparelhosSemHospital.add(aparelho);
                continue;
            }

            comHospital += quantidade;
            chamadosPorHospital.merge(hospital, quantidade, Integer::sum);
            aparelhosPorHospital.computeIfAbsent(hospital, chave -> new HashSet<>())
                    .add(aparelho);
        }

        JsonArray hospitais = new JsonArray();
        chamadosPorHospital.entrySet().stream()
                .sorted((a, b) -> {
                    int ordem = Integer.compare(b.getValue(), a.getValue());
                    return ordem != 0 ? ordem : a.getKey().compareToIgnoreCase(b.getKey());
                })
                .forEach(entrada -> {
                    JsonObject item = new JsonObject();
                    item.addProperty("nomeHospital", entrada.getKey());
                    item.addProperty("totalChamados", entrada.getValue());
                    item.addProperty("totalAparelhos",
                            aparelhosPorHospital.get(entrada.getKey()).size());
                    hospitais.add(item);
                });

        JsonObject resultado = new JsonObject();
        resultado.addProperty("inicio", inicio.toString());
        resultado.addProperty("fim", fim.toString());
        resultado.addProperty("totalChamados", chamados.size());
        resultado.addProperty("totalComHospital", comHospital);
        resultado.addProperty("totalSemHospital", semHospital);
        resultado.add("hospitais", hospitais);
        resultado.add("aparelhosSemHospital", aparelhosSemHospital);
        return resultado;
    }

    /**
     * Compara o tempo médio de atendimento de cada hospital com o SLA do fabricante.
     * Considera apenas chamados concluídos (com resolutiondate) para a média.
     */
    public JsonObject compararTempoMedioSlaPorHospital(
            LocalDate inicio, LocalDate fim, int slaMinutos)
            throws IOException, InterruptedException, SQLException {

        if (slaMinutos <= 0) {
            throw new IllegalArgumentException("O SLA em minutos deve ser maior que zero.");
        }
        if (inicio == null || fim == null || inicio.isAfter(fim)) {
            throw new IllegalArgumentException("Período inválido.");
        }

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        Set<String> aparelhos = new HashSet<>();
        Map<String, String> aparelhoPorChave = new HashMap<>();
        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            String aparelho = extrairAparelho(texto(chamado, "titulo"));
            if (!aparelho.isEmpty()) {
                aparelhos.add(aparelho);
                aparelhoPorChave.put(texto(chamado, "chave"), aparelho);
            }
        }

        Map<String, String> hospitalPorAparelho =
                new BancoClient().buscarHospitaisPorNumeroSerie(aparelhos);

        Map<String, Integer> totalPorHospital = new HashMap<>();
        Map<String, Integer> concluidosPorHospital = new HashMap<>();
        Map<String, Long> somaMinutosPorHospital = new HashMap<>();
        Map<String, Integer> dentroSlaPorHospital = new HashMap<>();

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            String aparelho = aparelhoPorChave.get(texto(chamado, "chave"));
            String hospital = aparelho == null ? null : hospitalPorAparelho.get(aparelho);
            if (hospital == null || hospital.isBlank()) {
                continue;
            }

            totalPorHospital.merge(hospital, 1, Integer::sum);
            if (chamado.get("aberto").getAsBoolean()) {
                continue;
            }

            long minutos = chamado.get("tempoMinutos").getAsLong();
            concluidosPorHospital.merge(hospital, 1, Integer::sum);
            somaMinutosPorHospital.merge(hospital, minutos, Long::sum);
            if (minutos <= slaMinutos) {
                dentroSlaPorHospital.merge(hospital, 1, Integer::sum);
            }
        }

        List<Map.Entry<String, Double>> medias = new ArrayList<>();
        for (String hospital : totalPorHospital.keySet()) {
            int concluidos = concluidosPorHospital.getOrDefault(hospital, 0);
            double media = concluidos == 0 ? 0.0
                    : (double) somaMinutosPorHospital.getOrDefault(hospital, 0L) / concluidos;
            medias.add(Map.entry(hospital, media));
        }
        medias.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));

        JsonArray hospitais = new JsonArray();
        for (Map.Entry<String, Double> entry : medias) {
            String hospital = entry.getKey();
            int concluidos = concluidosPorHospital.getOrDefault(hospital, 0);
            int dentroSla = dentroSlaPorHospital.getOrDefault(hospital, 0);
            double media = entry.getValue();
            double aderencia = concluidos == 0 ? 0.0
                    : Math.round((double) dentroSla / concluidos * 1000) / 10.0;

            JsonObject item = new JsonObject();
            item.addProperty("nomeHospital", hospital);
            item.addProperty("totalChamados", totalPorHospital.get(hospital));
            item.addProperty("totalConcluidos", concluidos);
            item.addProperty("tempoMedioMinutos", Math.round(media * 10) / 10.0);
            item.addProperty("slaFabricanteMinutos", slaMinutos);
            item.addProperty("diferencaMinutos",
                    Math.round((media - slaMinutos) * 10) / 10.0);
            item.addProperty("qtdDentroSla", dentroSla);
            item.addProperty("qtdForaSla", concluidos - dentroSla);
            item.addProperty("aderenciaPercentual", aderencia);
            hospitais.add(item);
        }

        long somaGeral = 0;
        int concluidosGeral = 0;
        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            if (!chamado.get("aberto").getAsBoolean()) {
                somaGeral += chamado.get("tempoMinutos").getAsLong();
                concluidosGeral++;
            }
        }

        JsonObject resultado = new JsonObject();
        resultado.addProperty("inicio", inicio.toString());
        resultado.addProperty("fim", fim.toString());
        resultado.addProperty("slaFabricanteMinutos", slaMinutos);
        resultado.addProperty("totalChamados", chamados.size());
        resultado.addProperty("totalConcluidos", concluidosGeral);
        resultado.addProperty("tempoMedioGeralMinutos", concluidosGeral == 0 ? 0.0
                : Math.round((double) somaGeral / concluidosGeral * 10) / 10.0);
        resultado.add("hospitais", hospitais);
        return resultado;
    }

    public Integer buscarQuantidadeConcluidos(LocalDate inicio, LocalDate fim) throws IOException, InterruptedException{
        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);
        long quantidade = 0;

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            if (!chamado.get("aberto").getAsBoolean()) {
                quantidade++;
            }
        }

        return Math.toIntExact(quantidade);
    }

    public Integer buscarQuantidadeEmAndamento(LocalDate inicio, LocalDate fim) throws IOException, InterruptedException{
        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);
        long quantidade = 0;

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();

            if (chamado.get("emAndamento").getAsBoolean()) {
                quantidade++;
            }
        }

        return Math.toIntExact(quantidade);
    }

    public Integer buscarQuantidadePendente(LocalDate inicio, LocalDate fim) throws IOException, InterruptedException{
        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);
        long quantidade = 0;

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();

            if (chamado.get("pendente").getAsBoolean()) {
                quantidade++;
            }
        }

        return Math.toIntExact(quantidade);
    }

    public Integer buscarQuantidadeAbertos(LocalDate inicio, LocalDate fim) throws IOException, InterruptedException{
        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);
        long quantidade = 0;

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            if (chamado.get("aberto").getAsBoolean()) {
                quantidade++;
            }
        }

        return Math.toIntExact(quantidade);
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

//    public Double calcularTempoMedioAtendimentoPeriodo(LocalDate inicio, LocalDate fim)
//            throws IOException, InterruptedException {
//
//        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);
//        long somaMinutos = 0;
//        int quantidade = 0;
//
//        for (JsonElement item : chamados) {
//            JsonObject chamado = item.getAsJsonObject();
//            if (!chamado.get("aberto").getAsBoolean()) {
//                somaMinutos += chamado.get("tempoMinutos").getAsLong();
//                quantidade++;
//            }
//        }
//
//        // Antes dividia por zero quando não havia chamados fechados -> NaN.
//        return quantidade == 0 ? 0.0 : (double) somaMinutos / quantidade;
//    }

    public Double buscarAderenciaSla(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {
        return buscarAderenciaSla(inicio, fim, null);
    }

    public Double buscarAderenciaSla(LocalDate inicio, LocalDate fim, Integer slaInformado)
            throws IOException, InterruptedException {

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        int slaMinutos = resolverSla(slaInformado).intValue();

        int totalChamados = 0;
        int chamadosDentroSla = 0;

        for (JsonElement elemento : chamados) {

            JsonObject chamado = elemento.getAsJsonObject();

            if (chamado.get("aberto").getAsBoolean()) {
                continue;
            }

            int tempoAtendimento = chamado.get("tempoMinutos").getAsInt();

            totalChamados++;

            if (tempoAtendimento <= slaMinutos) {
                chamadosDentroSla++;
            }
        }

        if (totalChamados == 0) {
            return 0.0;
        }

        return Math.round(
                (double) chamadosDentroSla / totalChamados * 1000
        ) / 10.0;
    }

    public Integer buscarQtdAderenciaSla(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {
        return buscarQtdAderenciaSla(inicio, fim, null);
    }

    public Integer buscarQtdAderenciaSla(LocalDate inicio, LocalDate fim, Integer slaInformado)
            throws IOException, InterruptedException {

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        int slaMinutos = resolverSla(slaInformado).intValue();

        int chamadosDentroSla = 0;

        for (JsonElement elemento : chamados) {

            JsonObject chamado = elemento.getAsJsonObject();

            if (chamado.get("aberto").getAsBoolean()) {
                continue;
            }

            int tempoAtendimento = chamado.get("tempoMinutos").getAsInt();

            if (tempoAtendimento <= slaMinutos) {
                chamadosDentroSla++;
            }
        }

        return chamadosDentroSla;
    }


    public Double calcularDesvioSla(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {
        return calcularDesvioSla(inicio, fim, null);
    }

    public Double calcularDesvioSla(LocalDate inicio, LocalDate fim, Integer slaInformado)
            throws IOException, InterruptedException {

        Double sla = resolverSla(slaInformado);
        Double tempoMedio = calcularTempoMedioAtendimentoTotal();

        return tempoMedio - sla;
    }

    public Double calcularTempoMedioAtendimentoPeriodo(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        long somaMinutos = 0;
        int quantidade = 0;

        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();

            if (!chamado.get("aberto").getAsBoolean()) {
                somaMinutos += chamado.get("tempoMinutos").getAsLong();
                quantidade++;
            }
        }

        return quantidade == 0 ? 0.0 : (double) somaMinutos / quantidade;
    }

    public Integer buscarQtdNaoAderenciaSla(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {
        return buscarQtdNaoAderenciaSla(inicio, fim, null);
    }

    public Integer buscarQtdNaoAderenciaSla(
            LocalDate inicio, LocalDate fim, Integer slaInformado)
            throws IOException, InterruptedException {

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        int slaMinutos = resolverSla(slaInformado).intValue();

        int chamadosForaSla = 0;

        for (JsonElement elemento : chamados) {

            JsonObject chamado = elemento.getAsJsonObject();

            if (chamado.get("aberto").getAsBoolean()) {
                continue;
            }

            int tempoAtendimento = chamado.get("tempoMinutos").getAsInt();

            if (tempoAtendimento > slaMinutos) {
                chamadosForaSla++;
            }
        }

        return chamadosForaSla;
    }


    public Double calcularSlaEmpresa() throws IOException, InterruptedException {
        return calcularSla(buscarTodosChamados());
    }

    /** SLA enviado pelo frontend tem prioridade; sem ele mantém o cálculo padrão. */
    private Double resolverSla(Integer slaInformado)
            throws IOException, InterruptedException {
        if (slaInformado == null) {
            return calcularSlaEmpresa();
        }
        return validarSlaInformado(slaInformado);
    }

    private static double validarSlaInformado(Integer slaInformado) {
        if (slaInformado <= 0) {
            throw new IllegalArgumentException("O SLA em minutos deve ser maior que zero.");
        }
        return slaInformado;
    }

    /** SLA (média + desvio + 10 min) calculado apenas com os chamados do período. */
    public Double calcularSlaPeriodo(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException {

        validarPeriodo(inicio, fim);
        return calcularSla(buscarTodosChamadosPeriodo(inicio, fim));
    }

    private static void validarPeriodo(LocalDate inicio, LocalDate fim) {
        if (inicio == null || fim == null || inicio.isAfter(fim)) {
            throw new IllegalArgumentException("Período inválido.");
        }
    }

    private static double calcularSla(JsonArray chamados) {
        if (chamados.isEmpty()) {
            return 0.0;
        }
        List<Long> minutosFechados = new ArrayList<>();
        for (JsonElement item : chamados) {
            JsonObject chamado = item.getAsJsonObject();
            if (!chamado.get("aberto").getAsBoolean()) {
                minutosFechados.add(chamado.get("tempoMinutos").getAsLong());
            }
        }
        return calcularSla(minutosFechados);
    }

    /** Mantém a mesma população na média e no desvio (só concluídos) + 10 min de folga. */
    private static double calcularSla(List<Long> minutosFechados) {
        if (minutosFechados.isEmpty()) {
            return 10.0;
        }

        double soma = 0.0;
        for (long minutos : minutosFechados) {
            soma += minutos;
        }
        double media = soma / minutosFechados.size();

        double somaDosQuadrados = 0.0;
        for (long minutos : minutosFechados) {
            double diferenca = media - minutos;
            somaDosQuadrados += diferenca * diferenca;
        }
        double desvio = Math.sqrt(somaDosQuadrados / minutosFechados.size());

        return media + desvio + 10;
    }

    /**
     * Desempenho da equipe em um período. A equipe são os responsáveis distintos dos
     * chamados do projeto. "Chamado do período" é todo issue criado ou fechado nele;
     * "atendido" é o issue com resolutiondate no período.
     *
     * O SLA é recalculado somente com os atendimentos do período
     * (média + desvio + 10 min), e não com o histórico inteiro.
     */
    public JsonObject buscarDesempenhoEquipe(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException, SQLException {
        return buscarDesempenhoEquipe(inicio, fim, null);
    }

    public JsonObject buscarDesempenhoEquipe(
            LocalDate inicio, LocalDate fim, Integer slaInformado)
            throws IOException, InterruptedException, SQLException {

        validarPeriodo(inicio, fim);

        JsonArray listaBruta = buscarIssues(
                "project = " + JIRA_PROJECT + " ORDER BY created ASC",
                "summary,status,priority,created,updated,resolutiondate,assignee");

        OffsetDateTime agora = OffsetDateTime.now();
        LocalDate fimExclusivo = fim.plusDays(1);

        Map<String, String> nomePorAccountId = new HashMap<>();
        List<ChamadoEquipe> chamados = new ArrayList<>();

        for (JsonElement item : listaBruta) {
            JsonObject issue = item.getAsJsonObject();
            JsonObject campos = issue.getAsJsonObject("fields");

            JsonObject assignee = campos.getAsJsonObject("assignee");
            String accountId = assignee == null || assignee.isJsonNull()
                    ? "" : texto(assignee, "accountId");
            if (!accountId.isEmpty()) {
                String nome = texto(assignee, "displayName");
                nomePorAccountId.putIfAbsent(accountId, nome.isEmpty() ? accountId : nome);
            }
            // Mesmo sem responsável o chamado entra na lista para fechar a contagem do dia.

            JsonObject limpo = limparChamado(item, agora);
            String titulo = texto(campos, "summary");
            OffsetDateTime criado = parseDataJira(texto(campos, "created"));
            OffsetDateTime atualizado = nuloOuAusente(campos, "updated")
                    ? criado : parseDataJira(texto(campos, "updated"));
            chamados.add(new ChamadoEquipe(
                    texto(issue, "key"),
                    accountId,
                    titulo,
                    extrairAparelho(titulo),
                    limpo.get("aberto").getAsBoolean()
                            && limpo.get("emAndamento").getAsBoolean(),
                    limpo.get("aberto").getAsBoolean()
                            && limpo.get("pendente").getAsBoolean(),
                    limpo.get("concluido").getAsBoolean(),
                    criado,
                    atualizado,
                    nuloOuAusente(campos, "resolutiondate")
                            ? null : parseDataJira(texto(campos, "resolutiondate")),
                    limpo.get("tempoMinutos").getAsLong()));
        }

        // SLA geral do período, usado como referência quando não há SLA informado.
        List<Long> minutosFechadosNoPeriodo = new ArrayList<>();
        for (ChamadoEquipe chamado : chamados) {
            if (chamado.resolvido != null
                    && noPeriodo(chamado.resolvido.toLocalDate(), inicio, fimExclusivo)) {
                minutosFechadosNoPeriodo.add(chamado.tempoMinutos);
            }
        }
        double sla = slaInformado == null
                ? calcularSla(minutosFechadosNoPeriodo)
                : validarSlaInformado(slaInformado);

        int totalCriadosPeriodo = 0;
        int totalSemResponsavel = 0;

        Map<String, Integer> totalPorResponsavel = new HashMap<>();
        Map<String, Integer> concluidosPorResponsavel = new HashMap<>();
        Map<String, Integer> emAndamentoPorResponsavel = new HashMap<>();
        Map<String, Integer> pendentesPorResponsavel = new HashMap<>();
        Map<String, List<Long>> minutosConcluidosPorResponsavel = new HashMap<>();

        for (ChamadoEquipe chamado : chamados) {
            // Base única: criados no período, igual a /api/dashboard/chamados/total.
            if (!noPeriodo(chamado.criado.toLocalDate(), inicio, fimExclusivo)) {
                continue;
            }
            totalCriadosPeriodo++;

            if (chamado.accountId.isEmpty()) {
                totalSemResponsavel++;
                continue;
            }

            totalPorResponsavel.merge(chamado.accountId, 1, Integer::sum);

            // Em andamento e pendentes ficam no total, mas não contam como concluídos.
            if (chamado.emAndamento) {
                emAndamentoPorResponsavel.merge(chamado.accountId, 1, Integer::sum);
            }
            if (chamado.pendente) {
                pendentesPorResponsavel.merge(chamado.accountId, 1, Integer::sum);
            }

            boolean fechadoNoPeriodo = chamado.resolvido != null
                    && noPeriodo(chamado.resolvido.toLocalDate(), inicio, fimExclusivo);
            if (chamado.concluido || fechadoNoPeriodo) {
                concluidosPorResponsavel.merge(chamado.accountId, 1, Integer::sum);
                minutosConcluidosPorResponsavel
                        .computeIfAbsent(chamado.accountId, chave -> new ArrayList<>())
                        .add(chamado.tempoMinutos);
            }
        }

        // Mesma regra de calcularTaxaRechamada: mesmo aparelho/tipo, até 7 dias
        // do anterior e no mínimo 60 s entre as criações. Sem filtro de período,
        // para bater com o total de /jira/rechamada.
        Map<String, OffsetDateTime> ultimaCriacaoPorGrupo = new HashMap<>();
        Map<String, Integer> rechamadasPorResponsavel = new HashMap<>();
        int totalRechamadas = 0;

        for (ChamadoEquipe chamado : chamados) {
            String aparelho = extrairAparelho(chamado.titulo);
            String tipo = extrairTipo(chamado.titulo);
            if (aparelho.isEmpty() || tipo.isEmpty()) {
                continue;
            }

            String grupo = aparelho + "|" + tipo;
            OffsetDateTime anterior = ultimaCriacaoPorGrupo.get(grupo);
            if (anterior != null) {
                long segundos = Duration.between(anterior, chamado.criado).getSeconds();
                if (segundos >= 60
                        && ChronoUnit.DAYS.between(anterior, chamado.criado) <= 7) {
                    totalRechamadas++;
                    if (!chamado.accountId.isEmpty()) {
                        rechamadasPorResponsavel.merge(chamado.accountId, 1, Integer::sum);
                    }
                }
            }
            ultimaCriacaoPorGrupo.put(grupo, chamado.criado);
        }

        // Chamados em andamento: resolve o hospital pelo número de série do aparelho.
        Set<String> aparelhosEmAndamento = new HashSet<>();
        for (ChamadoEquipe chamado : chamados) {
            if (chamado.emAndamento && !chamado.aparelho.isEmpty()) {
                aparelhosEmAndamento.add(chamado.aparelho);
            }
        }
        Map<String, String> hospitalPorAparelho =
                new BancoClient().buscarHospitaisPorNumeroSerie(aparelhosEmAndamento);

        List<JsonObject> funcionarios = new ArrayList<>();
        for (Map.Entry<String, String> entrada : nomePorAccountId.entrySet()) {
            String accountId = entrada.getKey();
            int total = totalPorResponsavel.getOrDefault(accountId, 0);
            int concluidos = concluidosPorResponsavel.getOrDefault(accountId, 0);
            int qtdEmAndamento = emAndamentoPorResponsavel.getOrDefault(accountId, 0);
            int qtdPendentes = pendentesPorResponsavel.getOrDefault(accountId, 0);
            int rechamadas = rechamadasPorResponsavel.getOrDefault(accountId, 0);

            // SLA individual: média + desvio dos concluídos dele no período + 10 min.
            List<Long> minutosConcluidos = minutosConcluidosPorResponsavel
                    .getOrDefault(accountId, new ArrayList<>());
            double slaFuncionario = calcularSla(minutosConcluidos);
            double slaEfetivo = slaInformado == null ? slaFuncionario : sla;
            int slaEfetivoMinutos = (int) slaEfetivo;

            int dentroSla = 0;
            for (long minutos : minutosConcluidos) {
                if (minutos <= slaEfetivoMinutos) {
                    dentroSla++;
                }
            }

            double aproveitamento = total == 0 ? 0.0
                    : Math.round((double) concluidos / total * 1000) / 10.0;
            String statusPlantao = total == 0 ? "SEM CHAMADOS"
                    : aproveitamento >= 80.0 ? "OK"
                    : aproveitamento >= 50.0 ? "ATENÇÃO" : "CRÍTICO";

            JsonObject item = new JsonObject();
            item.addProperty("nome", entrada.getValue());
            item.addProperty("accountId", accountId);
            item.addProperty("totalChamados", total);
            item.addProperty("totalPlantao", total);
            item.addProperty("qtdConcluidos", concluidos);
            item.addProperty("qtdAtendidos", concluidos);
            item.addProperty("qtdEmAndamento", qtdEmAndamento);
            item.addProperty("qtdPendentes", qtdPendentes);
            item.addProperty("slaFuncionarioMinutos", Math.round(slaFuncionario * 10) / 10.0);
            item.addProperty("slaMinutos", Math.round(slaEfetivo * 10) / 10.0);
            item.addProperty("aderenciaSla", concluidos == 0 ? 0.0
                    : Math.round((double) dentroSla / concluidos * 1000) / 10.0);
            item.addProperty("qtdDentroSla", dentroSla);
            item.addProperty("qtdRechamadas", rechamadas);
            item.addProperty("statusPlantao", statusPlantao);
            item.addProperty("statusPlantaoRatio", concluidos + "/" + total);
            item.addProperty("aproveitamentoPercentual", aproveitamento);

            // Cada pessoa tem no máximo um WIP: o mais recentemente atualizado.
            ChamadoEquipe emAndamento = null;
            for (ChamadoEquipe chamado : chamados) {
                if (!chamado.emAndamento || !accountId.equals(chamado.accountId)) {
                    continue;
                }
                if (emAndamento == null
                        || chamado.atualizado.isAfter(emAndamento.atualizado)) {
                    emAndamento = chamado;
                }
            }

            if (emAndamento == null) {
                item.addProperty("hospitalEmAndamento", "");
                item.add("chamadoEmAndamento", JsonNull.INSTANCE);
            } else {
                String hospital = emAndamento.aparelho.isEmpty()
                        ? "Sem aparelho identificado"
                        : hospitalPorAparelho.getOrDefault(
                                emAndamento.aparelho, "Sem hospital vinculado");
                item.addProperty("hospitalEmAndamento", hospital);

                JsonObject atual = new JsonObject();
                atual.addProperty("chave", emAndamento.chave);
                atual.addProperty("aparelho", emAndamento.aparelho);
                atual.addProperty("hospital", hospital);
                item.add("chamadoEmAndamento", atual);
            }

            funcionarios.add(item);
        }

        funcionarios.sort(Comparator.comparing(
                (JsonObject f) -> f.get("nome").getAsString(),
                String.CASE_INSENSITIVE_ORDER));

        JsonArray lista = new JsonArray();
        funcionarios.forEach(lista::add);

        JsonObject resultado = new JsonObject();
        resultado.addProperty("inicio", inicio.toString());
        resultado.addProperty("fim", fim.toString());
        resultado.addProperty("totalChamadosPeriodo", totalCriadosPeriodo);
        resultado.addProperty("totalSemResponsavel", totalSemResponsavel);
        resultado.addProperty("totalRechamadas", totalRechamadas);
        resultado.addProperty("slaPeriodoMinutos", Math.round(sla * 10) / 10.0);
        resultado.add("funcionarios", lista);
        return resultado;
    }

    /** Lista de funcionários de um período, sem os metadados do SLA. */
    public JsonArray buscarDesempenhoEquipePeriodo(LocalDate inicio, LocalDate fim)
            throws IOException, InterruptedException, SQLException {
        return buscarDesempenhoEquipePeriodo(inicio, fim, null);
    }

    public JsonArray buscarDesempenhoEquipePeriodo(
            LocalDate inicio, LocalDate fim, Integer slaInformado)
            throws IOException, InterruptedException, SQLException {
        return buscarDesempenhoEquipe(inicio, fim, slaInformado)
                .getAsJsonArray("funcionarios");
    }

    public JsonArray buscarDesempenhoEquipeDia(LocalDate dia)
            throws IOException, InterruptedException, SQLException {
        return buscarDesempenhoEquipeDia(dia, null);
    }

    public JsonArray buscarDesempenhoEquipeDia(LocalDate dia, Integer slaInformado)
            throws IOException, InterruptedException, SQLException {
        if (dia == null) {
            throw new IllegalArgumentException("Informe a data do plantão.");
        }
        return buscarDesempenhoEquipePeriodo(dia, dia, slaInformado);
    }

    /** Quem está com chamado em andamento agora e em qual hospital. */
    public JsonObject buscarEmAndamentoEquipe()
            throws IOException, InterruptedException, SQLException {
        return buscarEmAndamentoEquipe(null);
    }

    public JsonObject buscarEmAndamentoEquipe(Integer slaInformado)
            throws IOException, InterruptedException, SQLException {

        LocalDate hoje = LocalDate.now();
        JsonObject completo = buscarDesempenhoEquipe(hoje, hoje, slaInformado);
        JsonArray funcionarios = new JsonArray();

        for (JsonElement elemento : completo.getAsJsonArray("funcionarios")) {
            JsonObject funcionario = elemento.getAsJsonObject();
            if (funcionario.get("chamadoEmAndamento").isJsonNull()) {
                continue;
            }
            // Mantém todas as métricas do dia (chamados, SLA, rechamadas, plantão)
            // e acrescenta o hospital do WIP.
            funcionarios.add(funcionario);
        }

        JsonObject resultado = new JsonObject();
        resultado.addProperty("dia", hoje.toString());
        resultado.add("slaPeriodoMinutos", completo.get("slaPeriodoMinutos"));
        resultado.add("totalChamadosPeriodo", completo.get("totalChamadosPeriodo"));
        resultado.add("totalSemResponsavel", completo.get("totalSemResponsavel"));
        resultado.add("totalRechamadas", completo.get("totalRechamadas"));
        resultado.addProperty("totalEmAndamento", funcionarios.size());
        resultado.add("funcionarios", funcionarios);
        return resultado;
    }

    private static boolean noPeriodo(
            LocalDate data, LocalDate inicio, LocalDate fimExclusivo) {
        return !data.isBefore(inicio) && data.isBefore(fimExclusivo);
    }

    public String buscarChamadosPorResponsavel(String responsavel)
            throws IOException, InterruptedException {

        if (responsavel == null || responsavel.isBlank()) {
            throw new IllegalArgumentException("Informe o responsável.");
        }
        String nome = responsavel.trim();

        String accountId = buscarAccountIdPorNome(nome);
        String jql = "project = " + JIRA_PROJECT + " AND assignee = \"" + accountId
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

    /**
     * Considera rechamada um chamado do MESMO aparelho e do MESMO tipo de um chamado
     * anterior, criado até {@code diasJanela} dias depois daquele, desde que a diferença
     * entre as criações seja de pelo menos {@code minSegundos} (evita contar alertas
     * duplicados disparados no mesmo instante).
     *
     * Ex.: "[VP-067] ALERTA | cpu_percent acima do uso - 25/10/2026 19:11:00"
     *      -> aparelho "VP-067", tipo "cpu_percent acima do uso".
     */
    public JsonObject calcularTaxaRechamada(int diasJanela)
            throws IOException, InterruptedException {
        return calcularTaxaRechamada(diasJanela, 60);
    }

    public JsonObject calcularTaxaRechamada(int diasJanela, int minSegundos)
            throws IOException, InterruptedException {

        if (diasJanela <= 0) {
            throw new IllegalArgumentException("A janela em dias deve ser maior que zero.");
        }
        if (minSegundos < 0) {
            throw new IllegalArgumentException(
                    "O intervalo mínimo em segundos não pode ser negativo.");
        }

        String jql = "project = " + JIRA_PROJECT + " ORDER BY created ASC";
        JsonArray listaBruta = buscarIssues(jql, "summary,created");

        List<ChamadoRechamada> chamados = new ArrayList<>();
        for (JsonElement item : listaBruta) {
            JsonObject issue = item.getAsJsonObject();
            JsonObject campos = issue.getAsJsonObject("fields");

            String titulo = texto(campos, "summary");
            String aparelho = extrairAparelho(titulo);
            String tipo = extrairTipo(titulo);
            if (aparelho.isEmpty() || tipo.isEmpty()) {
                continue;
            }

            chamados.add(new ChamadoRechamada(
                    texto(issue, "key"), aparelho, tipo,
                    parseDataJira(texto(campos, "created"))));
        }

        chamados.sort(Comparator.comparing(c -> c.criado));

        Map<String, OffsetDateTime> ultimaCriacaoPorGrupo = new HashMap<>();
        JsonArray rechamadas = new JsonArray();

        for (ChamadoRechamada atual : chamados) {
            String chaveGrupo = atual.aparelho + "|" + atual.tipo;
            OffsetDateTime anterior = ultimaCriacaoPorGrupo.get(chaveGrupo);

            long segundos = anterior == null
                    ? 0
                    : Duration.between(anterior, atual.criado).getSeconds();

            if (anterior != null
                    && segundos >= minSegundos
                    && ChronoUnit.DAYS.between(anterior, atual.criado) <= diasJanela) {
                JsonObject detalhe = new JsonObject();
                detalhe.addProperty("chave", atual.chave);
                detalhe.addProperty("aparelho", atual.aparelho);
                detalhe.addProperty("tipo", atual.tipo);
                detalhe.addProperty("criado", atual.criado.toString());
                detalhe.addProperty("criadoAnterior", anterior.toString());
                detalhe.addProperty("diasDesdeCriacaoAnterior",
                        ChronoUnit.DAYS.between(anterior, atual.criado));
                detalhe.addProperty("segundosDesdeCriacaoAnterior", segundos);
                rechamadas.add(detalhe);
            }

            ultimaCriacaoPorGrupo.put(chaveGrupo, atual.criado);
        }

        JsonObject resultado = new JsonObject();
        resultado.addProperty("taxaRechamada", chamados.isEmpty() ? 0.0 : Math.round(
                (double) rechamadas.size() / chamados.size() * 1000) / 10.0);
        resultado.addProperty("totalChamados", chamados.size());
        resultado.addProperty("totalRechamadas", rechamadas.size());
        resultado.addProperty("janelaDias", diasJanela);
        resultado.addProperty("intervaloMinimoSegundos", minSegundos);
        resultado.add("rechamadas", rechamadas);
        return resultado;
    }

    /** Identifica o aparelho: primeiro [codigo] que não seja um id de alerta. */
    private static String extrairAparelho(String titulo) {
        Matcher matcher = BRACKET.matcher(titulo);
        while (matcher.find()) {
            String candidato = matcher.group(1).trim();
            if (!candidato.toLowerCase(Locale.ROOT).startsWith("alerta")) {
                return candidato;
            }
        }
        matcher.reset();
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    /** Normaliza o tipo: remove [aparelho], "ALERTA |", data/hora final e acentos. */
    private static String extrairTipo(String titulo) {
        String semColchetes = BRACKET.matcher(titulo).replaceAll(" ");
        String semData = TIMESTAMP_FINAL.matcher(semColchetes).replaceAll("");
        String tipo = semData.replaceFirst("(?i)^\\s*ALERTA\\s*\\|\\s*", "");

        return normalizar(tipo);
    }

    private static String normalizar(String valor) {
        return Normalizer.normalize(valor == null ? "" : valor, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    private static final class ChamadoEquipe {
        final String chave;
        final String accountId;
        final String titulo;
        final String aparelho;
        final boolean emAndamento;
        final boolean pendente;
        final boolean concluido;
        final OffsetDateTime criado;
        final OffsetDateTime atualizado;
        final OffsetDateTime resolvido;
        final long tempoMinutos;

        ChamadoEquipe(String chave, String accountId, String titulo, String aparelho,
                      boolean emAndamento, boolean pendente, boolean concluido,
                      OffsetDateTime criado, OffsetDateTime atualizado,
                      OffsetDateTime resolvido, long tempoMinutos) {
            this.chave = chave;
            this.accountId = accountId;
            this.titulo = titulo;
            this.aparelho = aparelho;
            this.emAndamento = emAndamento;
            this.pendente = pendente;
            this.concluido = concluido;
            this.criado = criado;
            this.atualizado = atualizado;
            this.resolvido = resolvido;
            this.tempoMinutos = tempoMinutos;
        }
    }

    private static final class ChamadoRechamada {
        final String chave;
        final String aparelho;
        final String tipo;
        final OffsetDateTime criado;

        ChamadoRechamada(String chave, String aparelho, String tipo, OffsetDateTime criado) {
            this.chave = chave;
            this.aparelho = aparelho;
            this.tipo = tipo;
            this.criado = criado;
        }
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

        String status = texto(campos.getAsJsonObject("status"), "name");
        String statusNormalizado = normalizar(status);
        boolean concluido = statusNormalizado.contains("conclu")
                || statusNormalizado.contains("done")
                || statusNormalizado.contains("fechad")
                || statusNormalizado.contains("resolv");
        boolean pendente = statusNormalizado.contains("pendent")
                || statusNormalizado.contains("pending")
                || statusNormalizado.contains("aguard");
        boolean emAndamento = statusNormalizado.contains("progress")
                || statusNormalizado.contains("andamento");

        JsonObject objLimpo = new JsonObject();
        objLimpo.addProperty("chave", texto(chamado, "key"));
        objLimpo.addProperty("titulo", texto(campos, "summary"));
        objLimpo.addProperty("status", status);
        objLimpo.addProperty("prioridade", prioridade);
        objLimpo.addProperty("aberto", estaAberto);
        objLimpo.addProperty("concluido", concluido);
        objLimpo.addProperty("pendente", pendente);
        objLimpo.addProperty("emAndamento", emAndamento);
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
