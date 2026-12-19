"use strict";

(() => {
  const el = (id) => document.getElementById(id);
  const state = { token: "", connected: false, templates: [], runs: [], detail: null, stale: false };
  let operation = null;
  let editorKey = "";
  let noticeVersion = 0;
  let renderedRuns = null;
  let renderedSelection = "";
  const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;
  const sha = /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/i;
  const statuses = {
    WAITING_REQUIREMENTS: ["Ждёт согласования требований", "amber"],
    WAITING_REVIEW: ["Ждёт ревью", "amber"],
    SIMULATION_COMPLETE: ["Симуляция завершена", "green"],
  };
  const jobs = {
    PENDING: ["Проверки в очереди", "amber"],
    RUNNING: ["Проверки выполняются", "amber"],
    SUCCEEDED: ["Проверки подготовлены", "green"],
    FAILED: ["Ошибка подготовки проверок", "red"],
  };
  const checks = {
    PASSED: ["Пройден", "green"], FAILED: ["Не пройден", "red"], SKIPPED: ["Пропущен", "amber"],
    MISSING: ["Нет результата", "red"], AMBIGUOUS: ["Неоднозначный результат", "red"],
  };
  const stepNames = {
    REQUIREMENTS_APPROVAL: "согласование требований", PLAN: "план", IMPLEMENT: "реализация",
    UX_CHECK: "проверка UX", CI: "проверки", REVIEW: "ревью",
  };
  const processNames = { feature: "Feature", hotfix: "Hotfix" };
  const label = (labels, key, fallback) => Object.hasOwn(labels, key) ? labels[key] : fallback;
  const processLabel = (name) => label(processNames, name, name);
  const builtins = [
    { process: "feature", version: 1, steps: ["REQUIREMENTS_APPROVAL", "PLAN", "IMPLEMENT", "CI", "REVIEW"] },
    { process: "hotfix", version: 1, steps: ["PLAN", "IMPLEMENT", "CI", "REVIEW"] },
  ];

  class ApiError extends Error {
    constructor(status) {
      super("API");
      this.status = status;
    }
  }

  function node(tag, className, value) {
    const n = document.createElement(tag);
    if (className) n.className = className;
    if (value !== undefined) n.textContent = String(value ?? "");
    return n;
  }

  function badge(n, pair) {
    n.textContent = pair[0];
    n.dataset.tone = pair[1] || "";
    return n;
  }

  function announce(message, kind = "info") {
    const n = el("notice");
    n.textContent = message;
    n.dataset.kind = kind;
    n.hidden = !message;
    noticeVersion += 1;
  }

  function cleanup(message = "", kind = "info") {
    operation?.abort();
    operation = null;
    Object.assign(state, { token: "", connected: false, templates: [], runs: [], detail: null, stale: false });
    for (const id of ["token", "process", "request", "run-id", "revise-request"]) el(id).value = "";
    editorKey = "";
    renderedRuns = null;
    renderedSelection = "";
    el("run-list").replaceChildren();
    el("decisions").replaceChildren();
    el("evidence").replaceChildren();
    el("process").replaceChildren();
    el("template-hint").textContent = "";
    el("run-count").textContent = "0";
    clearRun();
    render();
    announce(message, kind);
  }

  function clearRun() {
    for (const id of ["run-process", "run-uuid", "run-request", "run-status", "job-status", "action-hint"]) {
      el(id).textContent = "";
    }
    delete el("run-status").dataset.status;
    el("evidence").replaceChildren();
    el("decisions").replaceChildren();
  }

  async function api(path, signal, data) {
    signal.throwIfAborted();
    const headers = { Accept: "application/json", Authorization: "Bearer " + state.token };
    const options = { method: data === undefined ? "GET" : "POST", headers, signal,
      redirect: "error", credentials: "omit", cache: "no-store" };
    if (data !== undefined) {
      headers["Content-Type"] = "application/json";
      options.body = JSON.stringify(data);
    }
    const response = await fetch(path, options);
    signal.throwIfAborted();
    if (response.status === 401) {
      cleanup("Сессия не подтверждена сервером. Введите токен заново.", "error");
      throw new ApiError(401);
    }
    if (!response.ok) throw new ApiError(response.status);
    if (response.status === 204) return null;
    const value = await response.json();
    signal.throwIfAborted();
    return value;
  }

  function failureMessage(error) {
    switch (error.status) {
      case 400: return "Сервер отклонил запрос. Проверьте заполненные поля.";
      case 403: return "Токен не даёт доступа к этому действию.";
      case 404: return "Запуск не найден.";
      case 409: return "Ревизия или условия согласования изменились. Обновите карточку и проверьте данные.";
      case 429: return "Слишком много запросов. Повторите позже.";
      default: return "Не удалось получить ответ от сервера. Проверьте соединение и обновите данные.";
    }
  }

  async function perform(task, working, success = "") {
    if (operation) return;
    const controller = new AbortController();
    operation = controller;
    announce(working, "working");
    const initialNotice = noticeVersion;
    render();
    try {
      await task(controller.signal);
      controller.signal.throwIfAborted();
      if (noticeVersion === initialNotice) announce(success);
    } catch (error) {
      if (controller.signal.aborted) return;
      if (error.status === 409) state.stale = true;
      if (!state.connected) state.token = "";
      announce(failureMessage(error), "error");
    } finally {
      if (operation === controller) {
        operation = null;
        render();
      }
    }
  }

  function getId(value) {
    const id = typeof value === "string" ? value.trim().toLowerCase() : "";
    return uuid.test(id) ? id : null;
  }

  function endpoints(id, part = "") {
    return "/api/runs/" + encodeURIComponent(id) + part;
  }

  function array(value) {
    if (!Array.isArray(value)) throw new Error("Unexpected API response");
    return value;
  }

  async function loadOverview(signal) {
    const [templates, runs] = await Promise.all([
      api("/api/templates", signal),
      api("/api/runs?limit=100", signal),
    ]);
    const activeTemplates = array(templates);
    const activeRuns = array(runs);
    state.templates = activeTemplates;
    state.runs = activeRuns;
    renderTemplateChoices();
  }

  async function loadRun(id, signal) {
    const [run, job, evidence, decisions] = await Promise.all([
      api(endpoints(id), signal),
      api(endpoints(id, "/jobs"), signal),
      api(endpoints(id, "/evidence"), signal),
      api(endpoints(id, "/decisions"), signal),
    ]);
    if (run?.id !== id || !Number.isInteger(run.revision) || run.revision < 1) {
      throw new Error("Unexpected run");
    }
    const matches = (entry) => entry?.runId === id && entry?.revision === run.revision;
    state.stale = Boolean((job && !matches(job)) || (evidence && !matches(evidence.contract))
        || (evidence?.report && !matches(evidence.report)));
    state.detail = { run, job: state.stale ? null : job, evidence: state.stale ? null : evidence,
      decisions: array(decisions) };
    el("run-id").value = id;
    if (state.stale) announce("Во время загрузки изменилась ревизия. Нажмите «Обновить».", "error");
  }

  function renderTemplateChoices() {
    const input = el("process");
    const selected = input.value;
    input.replaceChildren(...state.templates.map((template) => {
      const option = node("option", "", processLabel(template.process) + " · v" + template.version);
      option.value = template.process;
      return option;
    }));
    if (state.templates.some((template) => template.process === selected)) input.value = selected;
  }

  function renderList(busy) {
    const list = el("run-list");
    const selected = state.detail?.run.id ?? "";
    el("run-count").textContent = String(state.runs.length);
    if (renderedRuns !== state.runs || renderedSelection !== selected) {
      renderedRuns = state.runs;
      renderedSelection = selected;
      if (!state.runs.length) {
        list.replaceChildren(node("li", "empty", "Пока нет запусков."));
      } else {
        list.replaceChildren(...state.runs.map((run) => {
          const item = node("li");
          const button = node("button", "run-row");
          button.type = "button";
          button.dataset.runId = run.id;
          if (run.id === selected) button.setAttribute("aria-current", "true");
          button.append(node("strong", "", run.request),
              node("span", "muted small", processLabel(run.process) + " · v" + run.version + " · r" + run.revision),
              badge(node("span", "badge"), label(statuses, run.status, ["Неизвестный статус", ""])));
          item.append(button);
          return item;
        }));
      }
    }
    for (const button of list.querySelectorAll("button")) button.disabled = busy;
  }

  function renderEvidence(item) {
    const view = el("evidence");
    view.replaceChildren();
    if (!item) {
      view.append(node("p", "muted small", "Для этой ревизии нет привязанного отчёта."));
      return;
    }
    const contract = item.contract;
    const report = item.report;
    const summary = node("p", "evidence-note small break");
    summary.append(node("span", "muted", "Коммит · "), node("code", "mono", contract.commit));
    view.append(summary);
    if (!report) {
      view.append(node("p", "muted small", "Коммит зафиксирован. Отчёт проверок ещё не получен."));
      return;
    }
    const result = node("p", "evidence-note small");
    const origin = report.origin === "CI_TOKEN" ? "CI" : "Внешний отчёт";
    result.append(badge(node("span", "badge"), report.passed
      ? [origin + " · критерии пройдены", "green"] : [origin + " · критерии не пройдены", "red"]));
    view.append(result);
    const criteria = node("ul", "evidence-list");
    for (const criterion of report.criteria ?? []) {
      const card = node("li", "evidence-item");
      const heading = node("div", "heading-row");
      heading.append(node("strong", "mono small", criterion.id), badge(node("span", "badge"),
          criterion.passed ? ["Пройден", "green"] : ["Не пройден", "red"]));
      const tests = node("ul", "test-list");
      for (const test of criterion.tests ?? []) {
        const row = node("li");
        row.append(node("code", "mono small break", test.test), badge(node("span", "badge"),
            label(checks, test.status, ["Неизвестно", ""])));
        tests.append(row);
      }
      card.append(heading, tests);
      criteria.append(card);
    }
    view.append(criteria);
  }

  const formatter = new Intl.DateTimeFormat("ru", { dateStyle: "short", timeStyle: "short" });

  function renderDecisions(decisions) {
    const timeline = el("decisions");
    const kinds = { APPROVE_REQUIREMENTS: "Требования согласованы", APPROVE_REVIEW: "Ревью подтверждено" };
    if (!decisions.length) {
      timeline.replaceChildren(node("li", "empty", "У этого запуска ещё нет решений."));
      return;
    }
    timeline.replaceChildren(...decisions.map((decision) => {
      const item = node("li", "decision-item");
      const heading = node("div", "heading-row");
      const timestamp = new Date(decision.at);
      const time = Number.isNaN(timestamp.getTime()) ? "" : formatter.format(timestamp);
      heading.append(node("strong", "small", label(kinds, decision.decision, "Решение")),
          node("span", "muted small", time));
      item.append(heading, node("span", "muted small break", "r" + decision.revision + " · " + decision.operator));
      if (decision.commit) item.append(node("code", "mono small break", decision.commit));
      return item;
    }));
  }

  function reviewReady(detail) {
    if (!detail || detail.job?.status !== "SUCCEEDED") return false;
    if (!detail.run.evidenceRequired) return true;
    const contract = detail.evidence?.contract;
    const report = detail.evidence?.report;
    const pilot = detail.run.process === "pilot-order-filter" || detail.run.process?.startsWith("pilot-order-filter-");
    if (pilot && !contract?.pilotCandidate) return false;
    return Boolean(report?.passed === true && report.origin === "CI_TOKEN" && sha.test(contract?.commit ?? "")
      && report.commit === contract.commit);
  }

  function renderRun(busy) {
    const detail = state.detail;
    el("run-detail").hidden = !detail;
    el("run-empty").hidden = Boolean(detail);
    el("checks-panel").hidden = !detail;
    el("history-panel").hidden = !detail;
    if (!detail) {
      clearRun();
      return;
    }
    const { run, job, evidence, decisions } = detail;
    el("run-process").textContent = processLabel(run.process) + " · v" + run.version + " / ревизия " + run.revision;
    el("run-uuid").textContent = run.id;
    el("run-request").textContent = run.request;
    el("run-status").dataset.status = run.status;
    badge(el("run-status"), label(statuses, run.status, ["Неизвестный статус", ""]));
    badge(el("job-status"), label(jobs, job?.status, ["Нет задания", ""]));

    const waitingRequirements = run.status === "WAITING_REQUIREMENTS";
    const waitingReview = run.status === "WAITING_REVIEW";
    const ready = reviewReady(detail);
    const mayRevise = waitingRequirements || waitingReview;
    el("approve-requirements").hidden = !waitingRequirements;
    el("approve-review").hidden = !waitingReview;
    el("approve-requirements").disabled = busy || state.stale || !waitingRequirements;
    el("approve-review").disabled = busy || state.stale || !waitingReview || !ready;
    el("revision-panel").hidden = !mayRevise;
    el("revise-request").disabled = busy || state.stale || !mayRevise;
    el("save-revision").disabled = busy || state.stale || !mayRevise;
    const key = run.id + ":" + run.revision;
    if (editorKey !== key) {
      editorKey = key;
      el("revise-request").value = run.request;
    }
    let hint = "";
    if (state.stale) hint = "Обновите карточку, прежде чем отправлять новое решение.";
    else if (waitingRequirements) hint = "Согласование относится только к показанной ревизии.";
    else if (waitingReview && job?.status !== "SUCCEEDED") hint = "Дождитесь подготовки проверок и обновите карточку.";
    else if (waitingReview && !ready) hint = "Для подтверждения нужен успешный отчёт CI для привязанного коммита.";
    else if (waitingReview) hint = "Подтвердите ревью вручную после проверки показанных данных.";
    else if (run.status === "SIMULATION_COMPLETE") hint = "Решения зарегистрированы. Эта панель не публикует код.";
    el("action-hint").textContent = hint;
    renderEvidence(evidence);
    renderDecisions(decisions);
  }

  function render() {
    const busy = Boolean(operation);
    el("login").hidden = state.connected;
    el("workspace").hidden = !state.connected;
    el("workspace").setAttribute("aria-busy", String(busy));
    el("token").disabled = busy;
    el("connect").disabled = busy;
    el("disconnect").hidden = !state.token;
    el("session-state").textContent = state.connected ? "Подключено" : state.token ? "Проверка доступа" : "Не подключено";
    el("session-state").classList.toggle("active", state.connected);
    if (!state.connected) return;

    const template = state.templates.find((entry) => entry.process === el("process").value);
    const missingBuiltin = builtins.some((builtin) => !state.templates.some((entry) => entry.process === builtin.process));
    el("process").disabled = busy || !state.templates.length;
    el("request").disabled = busy;
    el("start-run").disabled = busy || state.stale || !template;
    el("reload").disabled = busy;
    el("run-id").disabled = busy;
    el("open-run").disabled = busy;
    el("bootstrap-block").hidden = !missingBuiltin;
    el("bootstrap-templates").disabled = busy;
    el("template-hint").textContent = template ? "v" + template.version + " · "
      + (template.steps ?? []).map((step) => label(stepNames, step, step)).join(" → ")
      : state.templates.length ? "Выберите имя из опубликованных шаблонов." : "Нет опубликованных шаблонов.";
    renderList(busy);
    renderRun(busy);
  }

  async function mutate(path, payload, signal, id, note) {
    state.stale = true;
    let changed = false;
    try {
      const response = await api(path, signal, payload);
      changed = true;
      const runId = id || getId(response?.id ?? "");
      if (!runId) throw new Error("Unexpected run ID");
      el("run-id").value = runId;
      await loadOverview(signal);
      await loadRun(runId, signal);
      if (!state.stale) announce(note);
    } catch (error) {
      if (!signal.aborted && changed) {
        announce("Изменение принято. Не удалось обновить карточку; нажмите «Обновить».", "error");
        return;
      }
      throw error;
    }
  }

  el("connect-form").addEventListener("submit", (event) => {
    event.preventDefault();
    if (operation) return;
    const token = el("token").value.trim();
    el("token").value = "";
    if (!/^[A-Za-z0-9_-]{32,128}$/.test(token)) {
      announce("Введите токен оператора: 32–128 латинских букв, цифр, дефисов или подчёркиваний.", "error");
      return;
    }
    state.token = token;
    perform(async (signal) => {
      await loadOverview(signal);
      state.connected = true;
    }, "Проверяем доступ…", "Подключено.");
  });

  el("disconnect").addEventListener("click", () => {
    cleanup("Сессия завершена.");
    el("token").focus();
  });
  el("reload").addEventListener("click", () => perform(async (signal) => {
    const id = getId(el("run-id").value) || state.detail?.run.id;
    await loadOverview(signal);
    if (id) await loadRun(id, signal);
    else state.stale = false;
  }, "Обновляем запуски…", "Данные обновлены."));

  el("bootstrap-templates").addEventListener("click", () => perform(async (signal) => {
    const latest = array(await api("/api/templates", signal));
    for (const builtin of builtins) {
      if (!latest.some((item) => item.process === builtin.process)) {
        await api("/api/templates", signal, builtin);
      }
    }
    await loadOverview(signal);
  }, "Добавляем недостающие шаблоны…", "Базовые шаблоны доступны."));

  el("process").addEventListener("change", render);
  el("start-form").addEventListener("submit", (event) => {
    event.preventDefault();
    if (el("start-run").disabled) return;
    const process = el("process").value;
    const request = el("request").value.trim();
    if (!request || !state.templates.some((item) => item.process === process)) {
      announce("Выберите опубликованный шаблон и заполните требования.", "error");
      return;
    }
    perform((signal) => mutate("/api/runs", { process, request }, signal, null, "Запуск создан."),
      "Создаём запуск…");
  });

  function open(id) {
    if (!id) { announce("Введите корректный UUID запуска.", "error"); return; }
    perform(async (signal) => {
      state.detail = null;
      state.stale = false;
      editorKey = "";
      el("revise-request").value = "";
      render();
      await loadRun(id, signal);
    }, "Открываем запуск…");
  }

  el("open-form").addEventListener("submit", (event) => {
    event.preventDefault();
    if (!operation) open(getId(el("run-id").value));
  });
  el("run-list").addEventListener("click", (event) => {
    const button = event.target.closest("button[data-run-id]");
    if (button && !operation) open(getId(button.dataset.runId));
  });
  el("revision-form").addEventListener("submit", (event) => {
    event.preventDefault();
    if (el("save-revision").disabled || !state.detail) return;
    const request = el("revise-request").value.trim();
    if (!request) { announce("Введите требования для новой ревизии.", "error"); return; }
    const { id, revision } = state.detail.run;
    perform((signal) => mutate(endpoints(id, "/revisions"), { revision, request }, signal, id, "Новая ревизия сохранена."),
      "Сохраняем ревизию…");
  });

  function approve(decision) {
    const isReview = decision === "APPROVE_REVIEW";
    if (el(isReview ? "approve-review" : "approve-requirements").disabled || !state.detail) return;
    const { run, evidence } = state.detail;
    const commit = isReview ? evidence?.contract?.commit ?? null : null;
    perform((signal) => mutate(endpoints(run.id, "/decisions"), { revision: run.revision, decision, commit },
      signal, run.id, isReview ? "Ревью подтверждено." : "Требования согласованы."), "Записываем решение…");
  }

  el("approve-requirements").addEventListener("click", () => approve("APPROVE_REQUIREMENTS"));
  el("approve-review").addEventListener("click", () => approve("APPROVE_REVIEW"));
  window.addEventListener("pagehide", () => cleanup());
  render();
})();
