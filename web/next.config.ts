import type { NextConfig } from "next";

const config: NextConfig = {
  reactStrictMode: true,
  poweredByHeader: false,
  // This folder holds only the phone app. On the website, "/" is the landing page.
  redirects: async () => [{ source: "/", destination: "/mobile", permanent: false }],
};

export default config;
