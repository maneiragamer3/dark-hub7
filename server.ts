import dotenv from 'dotenv';
import express from 'express';
import fs from 'fs';
import path from 'path';
import { createDarkHubApp } from './server/app.ts';

dotenv.config();

async function bootstrap() {
  const PORT = Number(process.env.PORT || 3000);
  const instance = createDarkHubApp();

  if (process.env.NODE_ENV !== 'production') {
    const { createServer: createViteServer } = await import('vite');
    const vite = await createViteServer({
      server: { middlewareMode: true, hmr: false },
      appType: 'spa',
    });
    instance.app.use(vite.middlewares);
  } else {
    const distDir = path.resolve(process.cwd(), 'dist');
    if (fs.existsSync(distDir)) {
      instance.app.use(express.static(distDir));
      instance.app.get('*', (_req, res) => {
        res.sendFile(path.join(distDir, 'index.html'));
      });
    }
  }

  instance.httpServer.listen(PORT, '0.0.0.0', () => {
    console.log(`DARK HUB + Dark Bridge server listening on http://0.0.0.0:${PORT}`);
  });
}

bootstrap().catch((err) => {
  console.error('Failed to start DARK HUB server:', err);
  process.exit(1);
});
