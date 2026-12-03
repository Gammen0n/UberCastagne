import { generateKeyPairSync, sign } from 'node:crypto'
import { createServer } from 'node:http'

const issuer = 'http://order-test-idp:8099'
const project = 'order-test-project'
const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })
const kid = 'order-tests'
const publicJwk = { ...publicKey.export({ format: 'jwk' }), kid, use: 'sig', alg: 'RS256' }
const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url')

createServer((req, res) => {
  const url = new URL(req.url, issuer)
  res.setHeader('content-type', 'application/json')
  if (url.pathname === '/jwks') {
    res.end(JSON.stringify({ keys: [publicJwk] }))
  } else if (url.pathname === '/token') {
    const now = Math.floor(Date.now() / 1000)
    const role = url.searchParams.get('role') || 'client'
    const claims = {
      iss: issuer,
      aud: url.searchParams.get('aud') || project,
      sub: url.searchParams.get('sub') || 'client-one',
      iat: now,
      exp: now + 3600,
      age_verified: url.searchParams.get('age') !== 'false',
      [`urn:zitadel:iam:org:project:${project}:roles`]: { [role]: { 'order-test-org': 'test.invalid' } },
    }
    const input = `${encode({ alg: 'RS256', kid, typ: 'JWT' })}.${encode(claims)}`
    res.end(JSON.stringify({ token: `${input}.${sign('sha256', Buffer.from(input), privateKey).toString('base64url')}` }))
  } else {
    res.writeHead(404).end()
  }
}).listen(8099, '0.0.0.0')
