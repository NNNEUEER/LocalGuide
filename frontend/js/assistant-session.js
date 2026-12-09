const assistantSession = (() => {
  const businessTokenKey = "token";
  const agentTokenKey = "travelmind.agentToken";
  const sessionUrl = "/api/assistant/session";

  function agentToken() {
    return sessionStorage.getItem(agentTokenKey);
  }

  function sessionRequest(method) {
    const headers = { authorization: sessionStorage.getItem(businessTokenKey) };
    const cachedToken = agentToken();
    if (cachedToken) headers["X-Agent-Token"] = cachedToken;
    return fetch(sessionUrl, { method, headers, cache: "no-store", signal: AbortSignal.timeout(8000) });
  }

  function requireLogin() {
    sessionStorage.removeItem(businessTokenKey);
    sessionStorage.removeItem(agentTokenKey);
    sessionStorage.removeItem("userInfo");
    location.replace("/login.html?next=%2Fassistant.html");
  }

  async function open() {
    if (!sessionStorage.getItem(businessTokenKey)) {
      requireLogin();
      return false;
    }

    const response = await sessionRequest("GET");
    if (response.status === 401) {
      requireLogin();
      return false;
    }
    if (!response.ok) throw new Error("暂时无法取得助手会话，请稍后再试。");

    const result = await response.json();
    if (!result.success || !result.data?.agentToken) {
      throw new Error("暂时无法取得助手会话，请稍后再试。");
    }
    sessionStorage.setItem(agentTokenKey, result.data.agentToken);
    return true;
  }

  async function revoke() {
    if (agentToken() && sessionStorage.getItem(businessTokenKey)) {
      try {
        const response = await sessionRequest("DELETE");
        if (!response.ok && response.status !== 401 && response.status !== 403) throw new Error();
      } catch {
        throw new Error("暂时无法退出助手会话，请稍后重试。");
      }
    }
    sessionStorage.removeItem(agentTokenKey);
  }

  return { agentToken, open, revoke };
})();
