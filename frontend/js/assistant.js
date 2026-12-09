(() => {
  const messages = document.getElementById("messages");
  const emptyState = document.getElementById("empty-state");
  const chatStatus = document.getElementById("chat-status");
  const reloadButton = document.getElementById("reload-history");
  const input = document.getElementById("message-input");
  const sendButton = document.getElementById("send-message");
  let ready = false;
  let sending = false;

  function setStatus(text, reload = false) {
    chatStatus.textContent = text;
    reloadButton.hidden = !reload;
  }

  function updateControls() {
    input.disabled = !ready;
    sendButton.disabled = !ready || sending || !input.value.trim();
  }

  function scrollToLatest() {
    messages.scrollTop = messages.scrollHeight;
  }

  function appendMessage(role, text, id) {
    const entry = document.createElement("div");
    entry.className = `message ${role}`;
    if (id) entry.dataset.messageId = id;

    const speaker = document.createElement("span");
    speaker.className = "speaker";
    speaker.textContent = role === "user" ? "你" : "智能助手";

    const bubble = document.createElement("p");
    bubble.className = "bubble";
    bubble.textContent = text;

    entry.append(speaker, bubble);
    messages.append(entry);
    emptyState.hidden = true;
    return bubble;
  }

  function agentRequest(path, { headers, ...options } = {}) {
    return fetch(`/agent/${path}`, {
      ...options,
      headers: { ...headers, "X-Agent-Token": assistantSession.agentToken() },
      cache: "no-store"
    });
  }

  async function loadConversation() {
    ready = false;
    updateControls();
    setStatus("正在连接助手…");

    try {
      if (!await assistantSession.open()) return;
      const response = await agentRequest("history", { signal: AbortSignal.timeout(8000) });
      if (!response.ok) throw new Error();
      const { messages: history } = await response.json();
      if (!Array.isArray(history)) throw new Error();

      messages.replaceChildren();
      for (const message of history) {
        if ((message.role === "user" || message.role === "assistant") && typeof message.text === "string") {
          appendMessage(message.role, message.text, message.message_id);
        }
      }
      emptyState.hidden = messages.childElementCount > 0;
      scrollToLatest();
      ready = true;
      setStatus("");
    } catch {
      setStatus("暂时无法加载助手会话，请稍后重试。", true);
    } finally {
      updateControls();
    }
  }

  async function readServerEvents(stream, onEvent) {
    const reader = stream.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    let event = "message";
    let data = [];

    try {
      while (true) {
        const { done, value } = await reader.read();
        buffer += decoder.decode(value, { stream: !done });
        let newline;
        while ((newline = /\r\n|\n|\r/.exec(buffer))) {
          const end = newline.index + newline[0].length;
          if (!done && newline[0] === "\r" && end === buffer.length) break;
          const line = buffer.slice(0, newline.index);
          buffer = buffer.slice(end);

          if (line === "") {
            if (data.length) onEvent(event, data.join("\n"));
            event = "message";
            data = [];
          } else if (line.startsWith("event:")) {
            event = line.slice(6).replace(/^ /, "");
          } else if (line.startsWith("data:")) {
            data.push(line.slice(5).replace(/^ /, ""));
          }
        }
        if (done) break;
      }
    } catch (error) {
      await reader.cancel().catch(() => {});
      throw error;
    } finally {
      reader.releaseLock();
    }
  }

  function messageId() {
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    return Array.from(bytes, byte => byte.toString(16).padStart(2, "0")).join("");
  }

  const sendErrors = {
    400: "消息格式有误，请修改后重试。",
    409: "会话正在处理另一条请求或消息已提交，请稍后重试。",
    429: "发送过于频繁，请稍后再试。",
    502: "暂时连不上助手服务，请稍后再试。",
    503: "助手服务暂时不可用，请稍后再试。"
  };

  async function sendMessage(event) {
    event.preventDefault();
    const draft = input.value;
    const text = draft.trim();
    if (!ready || sending || !text) return;

    const id = messageId();
    let response;
    sending = true;
    updateControls();
    setStatus("正在发送…");

    try {
      response = await agentRequest("turns", {
        method: "POST",
        headers: { "Content-Type": "application/json", Accept: "text/event-stream" },
        body: JSON.stringify({ client_message_id: id, input: { type: "text", text } }),
        signal: AbortSignal.timeout(125000)
      });
      if (response.status === 401) {
        await loadConversation();
        if (ready) setStatus("会话已恢复，请重新发送消息。");
        return;
      }
      if (!response.ok) {
        setStatus(sendErrors[response.status] || "发送失败，请稍后再试。", response.status === 409);
        return;
      }
      if (!response.body || !response.headers.get("content-type")?.includes("text/event-stream")) {
        throw new Error();
      }

      if (input.value === draft) input.value = "";
      appendMessage("user", text, id);
      scrollToLatest();

      let reply;
      let completed = false;
      let streamError;
      await readServerEvents(response.body, (name, data) => {
        switch (name) {
          case "progress":
            setStatus("助手正在回复…");
            break;
          case "text_delta": {
            const { delta, message_id: replyId } = JSON.parse(data);
            if (typeof delta !== "string") break;
            const nearBottom = messages.scrollHeight - messages.scrollTop - messages.clientHeight < 40;
            reply ||= appendMessage("assistant", "", replyId);
            reply.append(delta);
            if (nearBottom) scrollToLatest();
            break;
          }
          case "error":
            streamError = JSON.parse(data).message || "这次回复未完成，请稍后再试。";
            setStatus(streamError, true);
            break;
          case "done":
            completed = JSON.parse(data).status === "completed";
            break;
        }
      });
      if (!completed && !streamError) throw new Error();
      setStatus(streamError || "", Boolean(streamError));
    } catch {
      setStatus(response?.ok ? "回复中断，可以重新加载已保存的消息。" : "连接中断，发送结果待确认。", true);
    } finally {
      sending = false;
      updateControls();
    }
  }

  document.getElementById("composer").addEventListener("submit", sendMessage);
  input.addEventListener("input", updateControls);
  input.addEventListener("keydown", event => {
    if (event.key !== "Enter" || event.shiftKey || event.isComposing || event.keyCode === 229) return;
    event.preventDefault();
    if (!sendButton.disabled) input.form.requestSubmit();
  });
  reloadButton.addEventListener("click", () => {
    if (!sending) loadConversation();
  });
  window.addEventListener("pageshow", event => {
    if (event.persisted) location.reload();
  });
  loadConversation();
})();
