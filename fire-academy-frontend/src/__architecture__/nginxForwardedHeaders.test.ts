import { describe, it, expect } from 'vitest'

/**
 * nginx.conf lives outside src/, so it is pulled in as raw text the same way the date-input gate
 * reads sources — through import.meta.glob rather than node:fs, which this package has no types for.
 */
const files = import.meta.glob('/nginx.conf', { query: '?raw', import: 'default', eager: true }) as Record<string, string>

// CF-Connecting-IP is on the list because RateLimitFilter reads it first: a block that does not
// overwrite it passes the caller's own value straight to the limiter.
const REQUIRED = ['X-Forwarded-For', 'X-Forwarded-Proto', 'X-Forwarded-Host', 'CF-Connecting-IP']

/** Splits the config into `location` blocks by brace depth, keeping each block's opening line. */
function locationBlocks(config: string): { name: string; body: string }[] {
  const lines = config.split('\n')
  const blocks: { name: string; body: string }[] = []
  for (let i = 0; i < lines.length; i++) {
    if (!/^\s*location\s/.test(lines[i])) continue
    let depth = 0
    let body = ''
    for (let j = i; j < lines.length; j++) {
      depth += (lines[j].match(/{/g) ?? []).length
      depth -= (lines[j].match(/}/g) ?? []).length
      body += lines[j] + '\n'
      if (depth === 0 && j > i) break
    }
    blocks.push({ name: lines[i].trim(), body })
  }
  return blocks
}

describe('nginx forwarded headers', () => {
  const config = Object.values(files)[0]

  it('shouldActuallyFindTheConfig', () => {
    // A glob that matches nothing would make every assertion below pass while checking nothing —
    // the same trap the date-input gate guards against.
    expect(config).toBeDefined()
    expect(config).toContain('proxy_pass http://fa_backend')
  })

  it('shouldSetEveryForwardedHeaderItselfInEveryBlockThatProxiesToTheBackend', () => {
    // nginx replaces only the headers it names; anything else the caller invents is passed through,
    // and the backend trusts X-Forwarded-* when it builds absolute URLs
    // (server.request.header.forwarded.strategy: framework). A proxying block missing these is a
    // request header deciding what our own addresses look like — which is exactly how the OAuth
    // callback address became bendable.
    const proxying = locationBlocks(config).filter(b => b.body.includes('proxy_pass'))
    expect(proxying.length).toBeGreaterThan(5)

    const offenders = proxying
      .filter(b => REQUIRED.some(h => !b.body.includes(`proxy_set_header ${h} `)))
      .map(b => b.name)

    expect(offenders).toEqual([])
  })

  it('shouldProxyToTheBackendOnlyThroughTheKeptAliveUpstream', () => {
    // Without it every proxied request opened a new connection that nginx closed itself, holding a
    // local port in TIME_WAIT for 60 s: ~470 req/s to the backend, then 502 "Address not available"
    // (measured 2026-12-04 on the climbing project's identical setup with its real backend image).
    const directives = config.split('\n').filter(line => !/^\s*#/.test(line)).join('\n')
    expect(directives).toMatch(/upstream\s+fa_backend\s*\{[^}]*\bkeepalive\s+\d+;[^}]*\bkeepalive_timeout\s+[1-4]s;/)

    const proxying = locationBlocks(directives).filter(b => b.body.includes('proxy_pass'))
    const offenders = proxying
      .filter(
        b =>
          !/proxy_pass\s+http:\/\/fa_backend[/;]/.test(b.body) ||
          !b.body.includes('proxy_http_version 1.1;') ||
          !b.body.includes('proxy_set_header Connection "";'),
      )
      .map(b => b.name)

    expect(offenders).toEqual([])
  })

  it('shouldNeverEchoTheCallersOwnForwardedProto', () => {
    // $http_x_forwarded_proto is the caller's word for it. Cloudflare reaches the origin over 443,
    // so $scheme is the honest answer and nothing needs the client's opinion. Comments are stripped
    // first: the note at the top of the config explains this rule by naming the variable, and a gate
    // that trips over its own documentation gets deleted rather than obeyed.
    const directives = config.split('\n').filter(line => !/^\s*#/.test(line)).join('\n')

    expect(directives).not.toContain('$http_x_forwarded_proto')
  })

  it('shouldTakeTheClientAddressOnlyFromCloudflareAndSendOnlyTheCheckedOne', () => {
    // Before 2026-12-22 a `map` copied $http_cf_connecting_ip into X-Forwarded-For whoever sent it,
    // and CF-Connecting-IP itself went to the backend untouched: with the origin firewall down, a
    // request straight to the server could name a new address on every try and walk past the per-IP
    // login limit. Now nginx trusts the header only from Cloudflare's ranges (realip) and both
    // headers carry the checked $remote_addr.
    const directives = config.split('\n').filter(line => !/^\s*#/.test(line)).join('\n')

    expect(directives).not.toContain('$http_cf_connecting_ip')
    expect(directives).toMatch(/^real_ip_header CF-Connecting-IP;$/m)

    const proxying = locationBlocks(directives).filter(b => b.body.includes('proxy_pass'))
    const offenders = proxying
      .filter(
        b =>
          !b.body.includes('proxy_set_header X-Forwarded-For $remote_addr;') ||
          !b.body.includes('proxy_set_header CF-Connecting-IP $remote_addr;'),
      )
      .map(b => b.name)
    expect(offenders).toEqual([])
  })

  it('shouldListEnoughCloudflareRangesForTheOriginFirewall', () => {
    // fire-academy-hub/setup-origin-firewall.sh reads its IPv4 list from these lines and refuses
    // fewer than 10 (Cloudflare publishes 15). Below that the deploy leaves the firewall unchanged
    // and only warns, so the threshold is checked here, where it fails loudly.
    const v4 = config.match(/^set_real_ip_from\s+\d{1,3}(\.\d{1,3}){3}\/\d{1,2};$/gm) ?? []
    expect(v4.length).toBeGreaterThanOrEqual(10)
  })
})
