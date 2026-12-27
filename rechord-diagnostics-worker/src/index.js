import { createRateLimiter, handleDiagnosticsRequest } from "./diagnostics.js";

const rateLimiter = createRateLimiter();

export default {
  async fetch(request, env) {
    return handleDiagnosticsRequest(request, env, { rateLimiter });
  },
};
