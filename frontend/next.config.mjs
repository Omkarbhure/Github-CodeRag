/** @type {import('next').NextConfig} */
const backendUrl = process.env.BACKEND_URL?.trim().replace(/\/$/, '');

const nextConfig = {
  reactStrictMode: true,
  ...(process.env.BUILD_STANDALONE === 'true' ? { output: 'standalone' } : {}),
  ...(backendUrl
    ? {
        async rewrites() {
          return [
            {
              source: '/api/:path*',
              destination: `${backendUrl}/api/:path*`,
            },
            {
              source: '/oauth2/:path*',
              destination: `${backendUrl}/oauth2/:path*`,
            },
            {
              source: '/login/oauth2/:path*',
              destination: `${backendUrl}/login/oauth2/:path*`,
            },
          ];
        },
      }
    : {}),
};

export default nextConfig;
