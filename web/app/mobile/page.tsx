import { cookies } from "next/headers";
import { MobileApp } from "@/components/mobile/MobileApp";
import { SESSION_COOKIE } from "@/lib/sync/http";

export default async function MobilePage({ searchParams }: { readonly searchParams: Promise<Record<string, string | string[] | undefined>> }) {
  const { code } = await searchParams;
  const linked = (await cookies()).has(SESSION_COOKIE);
  return <MobileApp linked={linked} code={typeof code === "string" && /^\d{6}$/.test(code) ? code : null} />;
}
