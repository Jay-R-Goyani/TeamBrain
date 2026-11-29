import { useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router";
import { userManager } from "@/auth/oidc";
import { Button } from "@/components/ui/button";

export function CallbackPage() {
  const navigate = useNavigate();
  const [failed, setFailed] = useState(false);
  const done = useRef(false);

  useEffect(() => {
    if (done.current) return;
    done.current = true;
    userManager
      .signinRedirectCallback()
      .then((user) => {
        const returnTo = (user.state as { returnTo?: string } | undefined)?.returnTo;
        // only paths inside this app: never an open redirect
        navigate(returnTo && returnTo.startsWith("/") && !returnTo.startsWith("//") ? returnTo : "/", { replace: true });
      })
      .catch(() => setFailed(true));
  }, [navigate]);

  if (failed) {
    return (
      <div className="p-10 text-center">
        <p>Sign-in didn't complete.</p>
        <Button className="mt-4" onClick={() => navigate("/", { replace: true })}>
          Back to TeamBrain
        </Button>
      </div>
    );
  }
  return <p className="p-10 text-center text-muted" role="status">Signing you in…</p>;
}
