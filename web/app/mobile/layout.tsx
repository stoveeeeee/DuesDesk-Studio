import type { Metadata, Viewport } from "next";
import type { ReactNode } from "react";

export const metadata: Metadata = {
  title: "DuesDesk Mobile",
  description: "Your chapter's dues, payment plans and door list, on your phone.",
  manifest: "/mobile/manifest.json",
  robots: { index: false, follow: false },
  referrer: "no-referrer",
  icons: { apple: [{ url: "/mobile/apple-touch-icon.png", sizes: "180x180" }] },
  appleWebApp: { capable: true, title: "DuesDesk", statusBarStyle: "default" },
  formatDetection: { telephone: false },
  // Next writes only the newer name. Older iPhones look for Apple's.
  other: { "apple-mobile-web-app-capable": "yes" },
};

export const viewport: Viewport = {
  width: "device-width",
  initialScale: 1,
  viewportFit: "cover",
  interactiveWidget: "resizes-content",
  colorScheme: "light dark",
  themeColor: [
    { media: "(prefers-color-scheme: light)", color: "#FFFFFF" },
    { media: "(prefers-color-scheme: dark)", color: "#15171C" },
  ],
};

export default function MobileLayout({ children }: { readonly children: ReactNode }) {
  return children;
}
