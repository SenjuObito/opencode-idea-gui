import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { McpServer } from '../types';
import type { CacheKeys } from '../types';
import { readToolsCache, writeCache, writeToolsCache } from '../utils';
import { useServerData } from './useServerData';
import { hostEventHandler, resetHostEvents } from '../../../utils/hostEventRegistry';

const sendToJavaMock = vi.hoisted(() => vi.fn());

vi.mock('../../../utils/bridge', () => ({
  sendToJava: (...args: unknown[]) => sendToJavaMock(...args),
}));

const cacheKeys: CacheKeys = {
  SERVERS: 'test.mcp.servers',
  STATUS: 'test.mcp.status',
  TOOLS: 'test.mcp.tools',
  LAST_SERVER_ID: 'test.mcp.last-server',
};

const server: McpServer = {
  id: 'server-a',
  name: 'Primary Server',
  server: { command: 'node' },
};

const translate = (key: string) => key;
const onLog = vi.fn();

function renderServerData() {
  return renderHook(() => useServerData({
    messagePrefix: '',
    cacheKeys,
    t: translate,
    onLog,
  }));
}

beforeEach(() => {
  localStorage.clear();
  sendToJavaMock.mockClear();
  onLog.mockClear();
});

afterEach(() => {
  resetHostEvents();
});

describe('useServerData terminal MCP status handling', () => {
  it('clears runtime and persisted tools when a matching server fails', () => {
    const hook = renderServerData();

    act(() => {
      hostEventHandler('mcp.servers')?.(JSON.stringify([server]));
      hook.result.current.setServerTools({
        [server.id]: { tools: [{ name: 'stale-tool' }], loading: false },
      });
      writeToolsCache(server.id, [{ name: 'stale-tool' }], cacheKeys);
    });

    act(() => {
      hostEventHandler('mcp.status')?.(JSON.stringify([{
        name: server.name,
        status: 'failed',
      }]));
    });

    expect(hook.result.current.serverTools[server.id]).toBeUndefined();
    expect(readToolsCache(server.id, cacheKeys)).toBeNull();
  });

  it('clears cached tools when terminal status arrives before the server list', () => {
    const hook = renderServerData();
    writeToolsCache(server.id, [{ name: 'stale-tool' }], cacheKeys);

    act(() => {
      hostEventHandler('mcp.status')?.(JSON.stringify([{
        name: server.name,
        status: 'needs-auth',
      }]));
    });

    expect(readToolsCache(server.id, cacheKeys)).not.toBeNull();

    act(() => {
      hostEventHandler('mcp.servers')?.(JSON.stringify([server]));
    });

    expect(readToolsCache(server.id, cacheKeys)).toBeNull();
    hook.unmount();
  });

  it('does not restore tools cached for a terminal server during startup', () => {
    writeCache(cacheKeys.SERVERS, [server]);
    writeCache(cacheKeys.STATUS, [{
      name: server.name,
      status: 'disabled',
    }]);
    writeToolsCache(server.id, [{ name: 'stale-tool' }], cacheKeys);

    const hook = renderServerData();

    // Startup no longer reads list/status cache; stale tools are cleared once
    // the host reports the server list and its terminal status.
    expect(hook.result.current.serverTools[server.id]).toBeUndefined();

    act(() => {
      hostEventHandler('mcp.servers')?.(JSON.stringify([server]));
      hostEventHandler('mcp.status')?.(JSON.stringify([{
        name: server.name,
        status: 'disabled',
      }]));
    });

    expect(readToolsCache(server.id, cacheKeys)).toBeNull();
    hook.unmount();
  });

  it('handles server status update when payload is wrapped in an object', () => {
    const hook = renderServerData();

    act(() => {
      hostEventHandler('mcp.servers')?.(JSON.stringify([server]));
    });

    act(() => {
      hostEventHandler('mcp.status')?.(JSON.stringify({
        success: true,
        provider: 'opencode',
        statuses: [{
          name: server.name,
          status: 'connected',
        }],
      }));
    });

    expect(hook.result.current.serverStatus.get(server.name)?.status).toBe('connected');
    expect(onLog).toHaveBeenCalledWith(
      expect.stringContaining('mcp.logs.statusUpdateComplete'),
      'success'
    );
    hook.unmount();
  });

  it('handles server list update when payload is wrapped in an object', () => {
    const hook = renderServerData();

    act(() => {
      hostEventHandler('mcp.servers')?.(JSON.stringify({
        success: true,
        servers: [server],
      }));
    });

    expect(hook.result.current.servers).toEqual([server]);
    expect(hook.result.current.loading).toBe(false);
    hook.unmount();
  });
});
