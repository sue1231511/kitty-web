# 网页 AI 聊天后端（Node 22 自带 node:sqlite，只依赖 ws）；名字、头像、域名走环境变量，见 docs/DEPLOY-generic.md
FROM node:22-slim
WORKDIR /app
ENV NODE_ENV=production DATA_DIR=/data PORT=3000
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --no-audit --no-fund
COPY server ./server
COPY web ./web
# 2026-12-17 起全站用系统无衬线字体（她嫌手写体看不清），不再构建时下载霞鹜文楷
# 聊天记录、设备列表存在 /data（Coolify 里挂持久卷）；目录先交给 node 用户，否则非 root 写不进去
RUN mkdir -p /data && chown node:node /data
VOLUME ["/data"]
EXPOSE 3000
HEALTHCHECK --interval=30s --timeout=5s CMD node -e "fetch('http://127.0.0.1:3000/healthz').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"
USER node
CMD ["node", "--disable-warning=ExperimentalWarning", "server/server.js"]
