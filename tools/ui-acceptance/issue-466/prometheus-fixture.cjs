const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');

const port = Number(process.argv[2]);
const stateDir = path.resolve(process.argv[3]);
if (!Number.isInteger(port) || port < 1024 || port > 65535) throw new Error('Use a nonprivileged local fixture port.');
const reportPath = path.join(stateDir, 'prometheus-observed.json');
const state = { schema: 'att-466-prometheus-fixture/v1', requestCount: 0, authorizedCount: 0, validQueryCount: 0, unexpectedCount: 0 };
function save() {
  const temporary = reportPath + '.tmp';
  fs.writeFileSync(temporary, JSON.stringify(state, null, 2) + '\n', { mode: 0o600 });
  fs.renameSync(temporary, reportPath);
}
save();
const server = http.createServer((request, response) => {
  const pathname = new URL(request.url || '/', 'http://127.0.0.1').pathname;
  if (request.method === 'GET' && pathname === '/health') {
    response.writeHead(200, { 'Content-Type': 'application/json' }).end('{"ok":true}');
    return;
  }
  if (request.method === 'GET' && pathname === '/api/v1/query_range') {
    state.requestCount += 1;
    if (request.headers.authorization === 'Bearer ATT466_TEST_ONLY_PROM_TOKEN') state.authorizedCount += 1;
    const params = new URL(request.url || '/', 'http://127.0.0.1').searchParams;
    if (params.get('query') === 'up') state.validQueryCount += 1;
    save();
    response.writeHead(200, { 'Content-Type': 'application/json' })
      .end('{"status":"success","data":{"resultType":"matrix","result":[]}}');
    return;
  }
  state.unexpectedCount += 1;
  save();
  response.writeHead(404, { 'Content-Type': 'application/json' }).end('{"error":"fixture route not found"}');
});
server.listen(port, '127.0.0.1');
for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => server.close(() => process.exit(0)));
