package bio.trace;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Consultas ao MySQL do BioTrace para saber onde cada equipamento está alocado. */
public class BancoClient {

    private static final String DB_URL = System.getenv("DB_URL");
    private static final String DB_USER = System.getenv("DB_USER");
    private static final String DB_PASS = System.getenv("DB_PASS");

    /**
     * Retorna o hospital de cada número de série informado.
     * Equipamento sem hospital vinculado recebe "Sem hospital vinculado".
     */
    public Map<String, String> buscarHospitaisPorNumeroSerie(Set<String> numerosSerie)
            throws SQLException {

        Map<String, String> resultado = new HashMap<>();
        if (numerosSerie == null || numerosSerie.isEmpty()) {
            return resultado;
        }
        validarCredenciais();

        StringBuilder sql = new StringBuilder(
                "SELECT e.numero_serie, "
                + "COALESCE(h.nome_hospital, 'Sem hospital vinculado') AS nome_hospital "
                + "FROM equipamento e "
                + "LEFT JOIN hospital h ON h.id_hospital = e.fk_hospital "
                + "WHERE e.numero_serie IN (");
        for (int i = 0; i < numerosSerie.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(")");

        try (Connection conexao = DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
             PreparedStatement consulta = conexao.prepareStatement(sql.toString())) {

            int indice = 1;
            for (String numeroSerie : numerosSerie) {
                consulta.setString(indice++, numeroSerie);
            }

            try (ResultSet linhas = consulta.executeQuery()) {
                while (linhas.next()) {
                    resultado.put(linhas.getString("numero_serie"),
                            linhas.getString("nome_hospital"));
                }
            }
        }

        return resultado;
    }

    private static void validarCredenciais() {
        if (DB_URL == null || DB_URL.isBlank()
                || DB_USER == null || DB_USER.isBlank()
                || DB_PASS == null || DB_PASS.isBlank()) {
            throw new IllegalStateException(
                    "Configure as variáveis de ambiente: DB_URL, DB_USER e DB_PASS.");
        }
    }
}
