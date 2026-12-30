FROM node:22-alpine
WORKDIR /app
ENV NODE_ENV=production
LABEL org.opencontainers.image.title="Medhā Voice & Hermes Platform"
LABEL org.opencontainers.image.description="Personal voice recorder timeline, Wear OS & Android backend, Hermes agent harness with all 31 Venice API tools, Telegram sync, and MCP server."
LABEL org.opencontainers.image.vendor="vivmuk"
LABEL org.opencontainers.image.source="https://github.com/vivmuk/medha-mcp"
LABEL org.opencontainers.image.version="1.0.0"

COPY package.json package-lock.json* ./
RUN npm ci --include=dev --no-fund
COPY tsconfig.json ./
COPY src ./src
COPY public ./public
RUN npm run build && npm prune --omit=dev && chmod -R a+rx /app/public

EXPOSE 3333
ENV VENICE_MCP_HTTP=1
ENV VENICE_MCP_HOST=0.0.0.0
ENV MEDHA_PUBLIC_DIR=/app/public
USER node
CMD ["node", "dist/cli.js", "--http"]
