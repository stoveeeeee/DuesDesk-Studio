"use client";

import { useEffect, useState } from "react";
import css from "./mobile.module.css";

export function Toast({ message }: { readonly message: string | null }) {
  const [text, setText] = useState(message); // Stays while the box fades out.
  useEffect(() => {
    if (message !== null) setText(message);
  }, [message]);
  return (
    <p className={css.toast} role="status" data-shown={message !== null}>
      {text}
    </p>
  );
}
