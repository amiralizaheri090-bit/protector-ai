import { createServer } from 'node:http';

const port = Number(process.env.PORT || 3000);

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

const tools = [
  {
    name: 'protector_health',
    description: 'Check Protector AI Manufact server health.',
    inputSchema: { type: 'object', properties: {}, additionalProperties: false },
  },
  {
    name: 'protector_status',
    description: 'Return Protector AI backend status. Cloudflare remains the default model provider.',
    inputSchema: { type: 'object', properties: {}, additionalProperties: false },
  },
];

function toolResult(name) {
  const payload = name === 'protector_health'
    ? { ok: true, service: 'protector-ai-manufact' }
    : {
        ok: true,
        service: 'protector-ai-manufact',
        defaultModelProvider: 'cloudflare',
        manufactRole: 'background-mcp',
      };
  return { content: [{ type: 'text', text: JSON.stringify(payload) }] };
}

async function readJson(req) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > 128 * 1024) throw new Error('body_too_large');
    chunks.push(chunk);
  }
  if (!chunks.length) return {};
  return JSON.parse(Buffer.concat(chunks).toString('utf8'));
}

const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url || '/', 'http://localhost');
    if (req.method === 'GET' && url.pathname === '/health') {
      return sendJson(res, 200, { ok: true, service: 'protector-ai-manufact' });
    }
    if (req.method === 'GET' && url.pathname === '/') {
      return sendJson(res, 200, {
        ok: true,
        service: 'protector-ai-manufact',
        mcp: '/mcp',
        defaultModelProvider: 'cloudflare',
      });
    }
    if (req.method === 'POST' && (url.pathname === '/mcp' || url.pathname === '/')) {
      const rpc = await readJson(req);
      const id = rpc.id ?? null;
      let result;
      if (rpc.method === 'initialize') {
        result = {
          protocolVersion: rpc.params?.protocolVersion || '2024-11-05',
          capabilities: { tools: {} },
          serverInfo: { name: 'protector-ai-manufact', version: '0.2.2' },
        };
      } else if (rpc.method === 'notifications/initialized') {
        res.writeHead(202);
        return res.end();
      } else if (rpc.method === 'ping') {
        result = {};
      } else if (rpc.method === 'tools/list') {
        result = { tools };
      } else if (rpc.method === 'tools/call') {
        const name = rpc.params?.name;
        if (!tools.some((tool) => tool.name === name)) {
          return sendJson(res, 200, {
            jsonrpc: '2.0',
            id,
            error: { code: -32602, message: 'Unknown tool' },
          });
        }
        result = toolResult(name);
      } else {
        return sendJson(res, 200, {
          jsonrpc: '2.0',
          id,
          error: { code: -32601, message: 'Method not found' },
        });
      }
      return sendJson(res, 200, { jsonrpc: '2.0', id, result });
    }
    return sendJson(res, 404, { error: { code: 'not_found', message: 'Not found' } });
  } catch {
    return sendJson(res, 400, { error: { code: 'invalid_request', message: 'Invalid request' } });
  }
});

server.listen(port, '0.0.0.0', () => {
  console.log(`Protector AI Manufact MCP server listening on port ${port}`);
});
