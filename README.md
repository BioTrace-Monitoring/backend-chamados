# backend-chamados

API Java 21 que consulta o Jira para a tela **Eficiência de Chamados** da Web BioTrace.

```text
Navegador → Express GET /chamados/<idEmpresa> → Java GET /jira/chamados → Jira Cloud
```

## Teste local pela Web BioTrace

1. No IntelliJ, execute `bio.trace.Main` com `JIRA_DOMINIO` (URL base do Jira, sem `/` no final), `JIRA_EMAIL` (e-mail da conta Atlassian) e `JIRA_API_TOKEN` (token da mesma conta). `JIRA_PROJECT` usa `IB` e `PORTA` usa `8080` por padrão. Para Express e Java na mesma máquina, deixe `CHAMADOS_WEB_IP` sem valor: a rota aceita requisições de loopback por padrão.
2. No `.env.dev` do `web-biotrace`, configure a URL fixa e o ID da empresa integrada **no Express**, e reinicie com `npm start`. Exemplo para a empresa `1`:

   ```env
   JAVA_CHAMADOS_URL=http://127.0.0.1:8080/jira/chamados
   JAVA_CHAMADOS_EMPRESA_ID=1
   ```

3. Faça login com um usuário da empresa configurada e abra [Eficiência de Chamados](http://localhost:3000/painel_cliente/dash-eficiencia-chamados.html). Veja `GET /chamados/<idEmpresa>` em **DevTools → Rede**. O Express inclui `empresaId` na resposta ao navegador e calcula a duração do atendimento.

Para testar diretamente o Java a partir da mesma máquina:

```powershell
curl.exe -i -H "Accept: application/json" http://127.0.0.1:8080/jira/chamados
```

- `404` com `JIRA_EMPRESA_NAO_CONFIGURADA` no Express: compare o ID em `/chamados/<idEmpresa>` com `JAVA_CHAMADOS_EMPRESA_ID`.
- `502`: confira o console do Java. Um `401` do Jira em `/myself` indica que a autenticação com a Atlassian falhou: confira a URL, o e-mail e se o token ainda é válido.
- `503` no Express: confira se ele carregou `JAVA_CHAMADOS_URL` e `JAVA_CHAMADOS_EMPRESA_ID`.

## Resposta do Java

O Java devolve `{"funcionarios":[...]}`, sem `empresaId`. Cada funcionário traz o `accountId` do Jira como `id`, o nome e a lista `chamados`. Usuários atribuíveis encontrados no projeto vêm com `chamados: []` quando não tiveram chamados concluídos nos últimos 12 meses.

Cada chamado traz a chave do Jira como `id`, `resolvidoEm` e `inicioAtendimento` (primeira transição para **Em andamento**, ou `null`). As datas usam ISO 8601 com fuso. `equipamento` vem do código entre colchetes no título, quando disponível, e `hospitalId` vem da etiqueta `hospital-<id>` ou do campo `JIRA_CAMPO_HOSPITAL_ID`, que devem conter o ID do BioTrace. A integração ainda não fornece `cargo`, `baseId` ou `deslocamentoEstimadoMinutos`.
