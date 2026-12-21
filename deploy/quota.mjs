// Both counters use Redis time and expire 60 seconds after the first admission.
// One atomic operation per bucket, shared by every worker in the environment.
const script = [
  "local n = redis.call('INCR', KEYS[1])",
  "local ttl = redis.call('PTTL', KEYS[1])",
  "if ttl < 0 then",
  "  redis.call('PEXPIRE', KEYS[1], ARGV[1])",
  "  ttl = tonumber(ARGV[1])",
  "end",
  "return {n, ttl}"
].join('\n');

export function createQuota(env, send = fetch) {
  const url = env.UPSTASH_REDIS_REST_URL;
  const token = env.UPSTASH_REDIS_REST_TOKEN;
  const scope = env.VERCEL_ENV === 'preview' ? 'preview' : 'production';
  const budgets = {requests: 6000, expensive: 60};
  return async function reserve(bucket) {
    let result;
    try {
      if (!token || !url || new URL(url).protocol !== 'https:' || !Object.hasOwn(budgets, bucket)) {
        throw new Error();
      }
      const key = 'vse:demo:' + scope + ':' + bucket;
      const response = await send(url, {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(2000),
        headers: {Authorization: 'Bearer ' + token, 'Content-Type': 'application/json'},
        body: JSON.stringify(['EVAL', script, '1', key, '60000'])
      });
      if (!response.ok) throw new Error();
      result = (await response.json()).result;
      if (!Array.isArray(result) || result.length !== 2 || !result.every(Number.isSafeInteger)
          || result[0] < 1 || result[1] < 0 || result[1] > 60000) throw new Error();
    } catch {
      // No secrets or upstream error bodies in logs, and no unlimited fallback on outages.
      throw Object.assign(new Error('Shared demo quota unavailable'), {status:503, retryAfter:'5'});
    }
    if (result[0] > budgets[bucket]) {
      throw Object.assign(new Error('Shared demo quota exceeded. Please retry later.'),
        {status:429, retryAfter:String(Math.max(1, Math.ceil(result[1] / 1000)))});
    }
  };
}
