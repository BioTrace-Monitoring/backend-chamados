# backend-chamados

API Java 21 que consulta o Jira para a tela **Eficiência de Chamados** da Web BioTrace.

```text
Navegador → Express GET /chamados/<idEmpresa> → Java GET /jira/chamados → Jira Cloud
```

## Teste local pela Web BioTrace

1. No IntelliJ, em **Run → Edit Configurations → bio.trace.Main → Environment variables**, configure `JIRA_EMAIL` e `JIRA_API_TOKEN` com o e-mail da conta Atlassian e o token criado nessa mesma conta. Escolha a URL pelo tipo de token:
   - **Com escopo:** configure `JIRA_CLOUD_ID` com o `cloudId` retornado por `https://<seu-site>.atlassian.net/_edge/tenant_info`. O Java usa `https://api.atlassian.com/ex/jira/<cloudId>`.
   - **Sem escopo:** deixe `JIRA_CLOUD_ID` vazio e configure `JIRA_DOMINIO=https://<seu-site>.atlassian.net`.

   Reinicie o Java após alterar as variáveis. `JIRA_PROJECT` usa `IB` e `PORTA` usa `8080` por padrão. Para Express e Java na mesma máquina, deixe `CHAMADOS_WEB_IP` sem valor: a rota aceita requisições de loopback por padrão.
2. No `.env.dev` do `web-biotrace`, configure a URL fixa e o ID da empresa integrada **no Express**, e reinicie com `npm start`. Exemplo para a empresa `2`:

   ```env
   JAVA_CHAMADOS_URL=http://127.0.0.1:8080/jira/chamados
   JAVA_CHAMADOS_EMPRESA_ID=2
   ```

3. Faça login com um usuário da empresa configurada e abra [Eficiência de Chamados](http://localhost:3000/painel_cliente/dash-eficiencia-chamados.html). Veja `GET /chamados/<idEmpresa>` em **DevTools → Rede**. O Express inclui `empresaId` na resposta ao navegador e calcula a duração do atendimento.

Para testar diretamente o Java a partir da mesma máquina:

```powershell
curl.exe -i -H "Accept: application/json" http://127.0.0.1:8080/jira/chamados
```

- `404` com `JIRA_EMPRESA_NAO_CONFIGURADA` no Express: compare o ID em `/chamados/<idEmpresa>` com `JAVA_CHAMADOS_EMPRESA_ID`.
- `502`: confira o console do Java para ver qual endpoint do Jira falhou. Se o Jira retornou `401`, confira se a URL corresponde ao tipo de token, se o e-mail é da mesma conta e se o token não venceu nem foi revogado. Se retornou `403`, confira o acesso da conta ao projeto e, para tokens com escopo, as permissões de leitura exigidas pelo endpoint.
- `401` só no navegador, com `200` no teste direto do Java: confira a sessão na Web BioTrace e faça login novamente.
- `503` no Express: confira se ele carregou `JAVA_CHAMADOS_URL` e `JAVA_CHAMADOS_EMPRESA_ID`.

## Resposta do Java

O Java devolve `{"funcionarios":[...]}`, sem `empresaId`. A rota pagina todos os chamados visíveis no projeto `JIRA_PROJECT`, sem filtros de status, período, responsável ou hospital. Cada funcionário traz o `accountId` do Jira como `id`, o nome e a lista `chamados`. Chamados sem responsável aparecem no grupo `{"id":"sem-responsavel","nome":"Sem responsável","chamados":[...]}`.

Cada chamado traz a chave do Jira como `id`, o `status` atual, `criadoEm`, `resolvidoEm` (`null` se ainda não houver data de resolução) e `inicioAtendimento` (primeira transição para **Em andamento**, ou `null`). As datas usam ISO 8601 com fuso. `equipamento` vem do código entre colchetes no título, quando disponível.

`nomeHospital` vem de uma linha da descrição do Jira, por exemplo `Hospital: Hospital São Lucas` ou `Nome do hospital: Hospital São Lucas`. Se o nome não for informado, o chamado continua na resposta com `nomeHospital: null`. A rota não usa mais `hospitalId`, a etiqueta `hospital-<id>` nem `JIRA_CAMPO_HOSPITAL_ID`.

Para agrupar ou filtrar os chamados na tela, use `nomeHospital`. Para listar também os hospitais sem chamados, consulte o cadastro de hospitais do BioTrace filtrando pela empresa da sessão. `JAVA_CHAMADOS_EMPRESA_ID` configura a integração de chamados no Express e não carrega o cadastro de hospitais.
