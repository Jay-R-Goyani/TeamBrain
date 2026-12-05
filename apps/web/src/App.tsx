import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { lazy, Suspense, type ReactNode } from "react";
import { BrowserRouter, Link, Navigate, Route, Routes, useLocation, useParams } from "react-router";
import { ApiError } from "./api/client";
import { AuthProvider } from "./auth/AuthProvider";
import { RequireUser } from "./auth/RequireUser";
import { ChatLayout } from "./components/chat/ChatLayout";
import { ErrorBoundary } from "./components/ErrorBoundary";
import { EmptyState } from "./components/States";
import { CallbackPage } from "./pages/CallbackPage";
import { ChatPage } from "./pages/ChatPage";

// the screens people open less often load on first use
const SearchPage = lazy(() => import("./pages/SearchPage").then((m) => ({ default: m.SearchPage })));
const PeoplePage = lazy(() => import("./pages/PeoplePage").then((m) => ({ default: m.PeoplePage })));
const EntityPage = lazy(() => import("./pages/EntityPage").then((m) => ({ default: m.EntityPage })));
const GraphPage = lazy(() => import("./pages/GraphPage").then((m) => ({ default: m.GraphPage })));
const DocumentPage = lazy(() => import("./pages/DocumentPage").then((m) => ({ default: m.DocumentPage })));
const AdminLayout = lazy(() => import("./pages/admin/AdminLayout").then((m) => ({ default: m.AdminLayout })));
const OverviewPage = lazy(() => import("./pages/admin/OverviewPage").then((m) => ({ default: m.OverviewPage })));
const ConnectionsPage = lazy(() => import("./pages/admin/ConnectionsPage").then((m) => ({ default: m.ConnectionsPage })));
const UsersPage = lazy(() => import("./pages/admin/UsersPage").then((m) => ({ default: m.UsersPage })));
const ActivityPage = lazy(() => import("./pages/admin/ActivityPage").then((m) => ({ default: m.ActivityPage })));
const RequestsPage = lazy(() => import("./pages/admin/RequestsPage").then((m) => ({ default: m.RequestsPage })));
const RequestTracePage = lazy(() => import("./pages/admin/RequestTracePage").then((m) => ({ default: m.RequestTracePage })));

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      // 4xx answers don't get better by asking again
      retry: (count, error) => !(error instanceof ApiError && error.status >= 400 && error.status < 500) && count < 2,
      refetchOnWindowFocus: false,
    },
  },
});

// the last line of defence: a crash outside the layouts' own boundaries still explains itself
function RouteBoundary({ children }: { children: ReactNode }) {
  const { pathname } = useLocation();
  return <ErrorBoundary resetKey={pathname}>{children}</ErrorBoundary>;
}

// links from before the chat redesign
function OldChatLink() {
  const { conversationId } = useParams();
  const { search } = useLocation();
  return <Navigate to={(conversationId ? `/c/${conversationId}` : "/") + search} replace />;
}

export function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <AuthProvider>
        <BrowserRouter>
          <RouteBoundary>
          <Routes>
            <Route path="/auth/callback" element={<CallbackPage />} />
            <Route
              path="/admin"
              element={
                <RequireUser>
                  <Suspense fallback={null}>
                    <AdminLayout />
                  </Suspense>
                </RequireUser>
              }
            >
              <Route index element={<OverviewPage />} />
              <Route path="connections" element={<ConnectionsPage />} />
              <Route path="users" element={<UsersPage />} />
              <Route path="activity" element={<ActivityPage />} />
              <Route path="requests" element={<RequestsPage />} />
              <Route path="requests/:traceId" element={<RequestTracePage />} />
            </Route>
            <Route
              element={
                <RequireUser>
                  <ChatLayout />
                </RequireUser>
              }
            >
              <Route index element={<ChatPage />} />
              <Route path="c/:conversationId" element={<ChatPage />} />
              <Route path="search" element={<Suspense fallback={null}><SearchPage /></Suspense>} />
              <Route path="documents/:id" element={<Suspense fallback={null}><DocumentPage /></Suspense>} />
              <Route path="people" element={<Suspense fallback={null}><PeoplePage /></Suspense>} />
              <Route path="entities/:id" element={<Suspense fallback={null}><EntityPage /></Suspense>} />
              <Route path="graph" element={<Suspense fallback={null}><GraphPage /></Suspense>} />
              <Route path="ask" element={<OldChatLink />} />
              <Route path="ask/:conversationId" element={<OldChatLink />} />
              <Route
                path="*"
                element={
                  <EmptyState title="Page not found">
                    <Link to="/" className="text-accent hover:underline">
                      Back to TeamBrain
                    </Link>
                  </EmptyState>
                }
              />
            </Route>
          </Routes>
          </RouteBoundary>
        </BrowserRouter>
      </AuthProvider>
    </QueryClientProvider>
  );
}
