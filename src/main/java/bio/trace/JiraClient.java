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

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        int slaMinutos = calcularSlaEmpresa().intValue();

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

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        int slaMinutos = calcularSlaEmpresa().intValue();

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


    public Double calcularDesvioSla(LocalDate inicio, LocalDate fim) throws IOException, InterruptedException {

        Double sla = calcularSlaEmpresa();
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

        JsonArray chamados = buscarTodosChamadosPeriodo(inicio, fim);

        int slaMinutos = calcularSlaEmpresa().intValue();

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
