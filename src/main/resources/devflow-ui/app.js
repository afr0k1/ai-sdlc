"use strict";

(() => {
  const el = (id) => document.getElementById(id);
  const state = { token: "", connected: false, templates: [], runs: [], detail: null, stale: false, ragAvailable: false, editor: null };
  let operation = null;
  let localOperator = false;
  let accessModeKnown = false;
  let autonomousTimer = null;
  let autonomousRequest = null;
  let editingMemoryRule = null;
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
  function runStatus(run) {
    if (run.status === "SIMULATION_COMPLETE" && run.evidenceRequired === true
        && run.reviewApprovedRevision === run.revision) {
      return ["Ревью подтверждено", "green"];
    }
    return label(statuses, run.status, ["Неизвестный статус", ""]);
  }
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
  const pilotScopes = {
    "pilot-order-filter": ["BACKEND", "Backend"],
    "pilot-order-view": ["FRONTEND", "Frontend"],
    "pilot-order-stack": ["FULLSTACK", "Fullstack"],
  };
  const pilotScope = (name) => Object.entries(pilotScopes).find(([prefix]) =>
    name === prefix || name?.startsWith(prefix + "-"))?.[1];
  const processLabel = (name) => pilotScope(name)?.[1] ?? label(processNames, name, name);
  const stepOrder = ["REQUIREMENTS_APPROVAL", "PLAN", "IMPLEMENT", "UX_CHECK", "CI", "REVIEW"];
  const processKey = /^[a-z][a-z0-9-]{0,63}$/;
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

  function startNotice(message, kind = "info") {
    const n = el("start-notice");
    n.textContent = message;
    n.dataset.kind = kind;
    n.hidden = !message;
  }

  function cleanup(message = "", kind = "info") {
    stopAutonomousPolling();
    startNotice("");
    operation?.abort();
    operation = null;
    Object.assign(state, { token: "", connected: false, templates: [], runs: [], detail: null, stale: false, ragAvailable: false });
    for (const id of ["token", "process", "request", "run-id", "revise-request"]) el(id).value = "";
    editorKey = "";
    renderedRuns = null;
    renderedSelection = "";
    el("run-list").replaceChildren();
    el("decisions").replaceChildren();
    el("evidence").replaceChildren();
    el("process").replaceChildren();
    el("require-rag-draft").checked = false;
    el("require-rag-draft").disabled = true;
    el("require-rag-hint").textContent = "";
    el("template-hint").textContent = "";
    el("run-count").textContent = "0";
    clearRun();
    clearTemplateEditor();
    resetProjectMemory();
    el("memory-content").hidden = true;
    el("memory-list").replaceChildren();
    el("memory-history").replaceChildren();
    el("memory-history-title").hidden = true;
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
    clearRequirements();
    clearRepair();
    clearComparison();
  }

  async function api(path, signal, data) {
    signal.throwIfAborted();
    const headers = { Accept: "application/json" };
    if (localOperator) headers["X-DevFlow-Local"] = "1";
    else headers.Authorization = "Bearer " + state.token;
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

  const autonomousStages = {
    checking_baseline: ["Проверяем исходный код", "amber"],
    generating: ["Модель пишет код", "amber"],
    checking_attempt: ["Компиляция и тесты", "amber"],
    retrying: ["Готовим следующую попытку", "amber"],
    ready_for_review: ["Патч готов к ревью", "green"],
    already_passes: ["Исходный код уже проходит тесты", "green"],
    invalid_baseline: ["Исходный код не компилируется", "red"],
    attempts_exhausted: ["Попытки исчерпаны", "red"],
    failed: ["Ошибка выполнения. См. вывод CLI", "red"],
    interrupted: ["Работа прервана", "red"],
  };
  const autonomousResults = {
    passed: ["Тесты прошли", "green"],
    test_failed: ["Тесты не прошли", "red"],
    compile_failed: ["Ошибка компиляции", "red"],
    no_change: ["Модель вернула прежний код", "amber"],
  };
  const activeStages = new Set(["checking_baseline", "generating", "checking_attempt", "retrying"]);

  function stopAutonomousPolling() {
    clearTimeout(autonomousTimer);
    autonomousRequest?.abort();
    autonomousRequest = null;
    el("autonomous-count").textContent = "";
    el("autonomous-notice").textContent = "Загружаем ход выполнения…";
    el("autonomous-runs").replaceChildren();
  }

  function showAutonomousRuns(runs) {
    if (!Array.isArray(runs)) throw new Error("Unexpected progress response");
    const rows = runs.slice(0, 20).flatMap((run) => {
      if (!run || !uuid.test(run.id) || !sha.test(run.baseCommit) || !Object.hasOwn(autonomousStages, run.status)
          || !Array.isArray(run.attempts) || !Number.isInteger(run.currentAttempt)
          || !Number.isInteger(run.maxAttempts)) return [];
      const updated = new Date(run.updatedAt);
      if (Number.isNaN(updated.getTime())) return [];
      const stale = activeStages.has(run.status) && Date.now() - updated.getTime() > 180000;
      const item = node("li", "autonomous-item");
      const header = node("div", "heading-row autonomous-row");
      header.append(node("strong", "break", run.target + " · " + run.id.slice(0, 8)),
        badge(node("span", "badge"), stale ? ["Нет свежих обновлений", "amber"] : autonomousStages[run.status]));
      const metadata = node("p", "muted small break", "Основа: " + run.baseCommit.slice(0, 8)
        + (run.currentAttempt ? " · Попытка " + run.currentAttempt + " из " + run.maxAttempts : "")
        + " · " + updated.toLocaleString("ru-RU"));
      const details = node("ol", "autonomous-steps");
      if (Object.hasOwn(autonomousResults, run.baseline)) {
        const baseline = node("li", "autonomous-row");
        baseline.append(node("span", "", "Исходный код"),
          badge(node("span", "badge"), autonomousResults[run.baseline]));
        details.append(baseline);
      }
      for (const attempt of run.attempts.slice(0, 3)) {
        if (!attempt || !Number.isInteger(attempt.number) || !Object.hasOwn(autonomousResults, attempt.status)) continue;
        const line = node("li", "autonomous-row");
        line.append(node("span", "", "Попытка " + attempt.number),
          badge(node("span", "badge"), autonomousResults[attempt.status]));
        details.append(line);
      }
      item.append(header, metadata);
      if (details.children.length) item.append(details);
      if (run.status === "ready_for_review") item.append(node("p", "muted small",
        "Патч сохранён в папке результата CLI. Код не публиковался автоматически."));
      return [item];
    });
    el("autonomous-runs").replaceChildren(...rows);
    el("autonomous-count").textContent = rows.length ? String(rows.length) : "";
    el("autonomous-notice").textContent = rows.length ? "" : "Пока нет запусков. Запустите автономную задачу из CLI.";
  }

  async function pollAutonomous() {
    if (!state.connected || autonomousRequest) return;
    const controller = new AbortController();
    autonomousRequest = controller;
    const timeout = setTimeout(() => controller.abort(), 10000);
    try {
      showAutonomousRuns(await api("/api/autonomous-runs", controller.signal));
    } catch (error) {
      if (state.connected && autonomousRequest === controller) {
        el("autonomous-notice").textContent = "Не удалось обновить статусы. Повторяем автоматически.";
      }
    } finally {
      clearTimeout(timeout);
      if (autonomousRequest === controller) {
        autonomousRequest = null;
        if (state.connected) autonomousTimer = setTimeout(pollAutonomous, 2500);
      }
    }
  }

  function failureMessage(error) {
    switch (error.status) {
      case 400: return "Сервер отклонил запрос. Проверьте заполненные поля.";
      case 403: return localOperator ? "Локальный доступ отклонён. Откройте панель через 127.0.0.1."
        : "Токен не даёт доступа к этому действию.";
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
    const [templates, runs, capabilities] = await Promise.all([
      api("/api/templates", signal),
      api("/api/runs?limit=100", signal),
      api("/api/capabilities", signal),
    ]);
    state.ragAvailable = capabilities?.requirementsDraftAvailable === true;
    const activeTemplates = array(templates);
    const activeRuns = array(runs);
    state.templates = activeTemplates;
    state.runs = activeRuns;
    renderTemplateChoices();
  }

  function templateEndpoint(process) {
    if (!processKey.test(process)) throw new Error("Unexpected process");
    return "/api/templates/" + encodeURIComponent(process) + "/versions";
  }

  function templateValid(template, process) {
    return template?.process === process && Number.isInteger(template.version) && template.version > 0
      && Array.isArray(template.steps) && ["PLAN", "IMPLEMENT", "CI", "REVIEW"]
        .every((step) => template.steps.includes(step))
      && template.steps.every((step, index) => stepOrder.includes(step)
        && (index === 0 || stepOrder.indexOf(step) > stepOrder.indexOf(template.steps[index - 1])));
  }

  function knownLatest(process, template) {
    const current = state.templates.find((entry) => entry.process === process);
    if (!current || template.version > current.version) {
      state.templates = current
        ? state.templates.map((entry) => entry.process === process ? template : entry)
        : [...state.templates, template];
      renderTemplateChoices();
    }
  }

  async function loadTemplateEditor(process, signal) {
    const history = array(await api(templateEndpoint(process), signal));
    if (!history.length || !history.every((template, index) => templateValid(template, process)
        && (!index || history[index - 1].version > template.version))) {
      throw new Error("Unexpected template history");
    }
    const base = history[0];
    knownLatest(process, base);
    state.editor = {
      process, base, history, ux: base.steps.includes("UX_CHECK"),
      requirements: base.steps.includes("REQUIREMENTS_APPROVAL"),
      blocked: false, published: null, warning: "",
    };
  }

  function clearTemplateEditor() {
    state.editor = null;
    el("template-editor").hidden = true;
    el("open-template-editor").setAttribute("aria-expanded", "false");
    for (const id of ["template-editor-process", "template-current-version", "template-base-version",
      "template-proposed-version", "template-requirements-hint", "template-editor-notice"]) el(id).textContent = "";
    el("template-editor-notice").hidden = true;
    delete el("template-editor-notice").dataset.kind;
    for (const id of ["template-ux-check", "template-requirements-approval"]) {
      el(id).checked = false;
      el(id).disabled = true;
    }
    el("template-step-preview").replaceChildren();
    el("template-history").replaceChildren();
  }

  function proposedSteps(editor) {
    return stepOrder.filter((step) => step === "UX_CHECK" ? editor.ux
      : step === "REQUIREMENTS_APPROVAL" ? editor.requirements : editor.base.steps.includes(step));
  }

  function sameSteps(first, second) {
    return first.length === second.length && first.every((step, index) => step === second[index]);
  }

  function renderTemplateEditor(busy) {
    const editor = state.editor;
    el("template-editor").hidden = !editor;
    el("open-template-editor").setAttribute("aria-expanded", String(Boolean(editor)));
    if (!editor) return;
    const latest = state.templates.find((item) => item.process === editor.process) ?? editor.history[0];
    if (!editor.published && latest.version !== editor.base.version) {
      editor.blocked = true;
      editor.warning = "Опубликована более новая версия. Загрузите версии и заново подготовьте изменения.";
    }
    const steps = proposedSteps(editor);
    const changed = !sameSteps(steps, editor.base.steps);
    const locked = Boolean(editor.blocked || editor.published);
    el("template-editor-process").textContent = processLabel(editor.process);
    el("template-current-version").textContent = "v" + latest.version;
    el("template-base-version").textContent = "v" + editor.base.version;
    el("template-proposed-version").textContent = "v" + (editor.base.version + 1);
    el("template-requirements-approval").checked = editor.requirements;
    el("template-requirements-approval").disabled = busy || locked || editor.process !== "hotfix";
    el("template-ux-check").checked = editor.ux;
    el("template-ux-check").disabled = busy || locked;
    el("template-requirements-hint").textContent = editor.process === "hotfix"
      ? "В Hotfix согласование можно включить или пропустить."
      : "Для этого шаблона этап согласования не редактируется.";
    el("close-template-editor").disabled = busy;
    el("reload-template-editor").disabled = busy;
    el("publish-template").disabled = busy || locked || !changed;
    el("template-step-preview").replaceChildren(...steps.map((step) => {
      const row = node("li", "", label(stepNames, step, step));
      row.dataset.step = step;
      return row;
    }));
    el("template-history").replaceChildren(...editor.history.map((version) => {
      const row = node("li");
      row.dataset.version = String(version.version);
      row.append(node("strong", "mono small", "v" + version.version),
        node("p", "muted small", version.steps.map((step) => label(stepNames, step, step)).join(" → ")));
      return row;
    }));
    const hint = el("template-editor-notice");
    hint.textContent = editor.warning || (editor.published ? "Версия опубликована. Чтобы редактировать её, загрузите версии."
      : !changed ? "Измените этапы перед публикацией." : "");
    hint.dataset.kind = editor.warning ? "error" : "info";
    hint.hidden = !hint.textContent;
  }

  async function publishTemplate(signal) {
    const editor = state.editor;
    const steps = proposedSteps(editor);
    editor.blocked = true;
    try {
      const published = await api(templateEndpoint(editor.process), signal, { baseVersion: editor.base.version, steps });
      if (!templateValid(published, editor.process) || published.version !== editor.base.version + 1
          || !sameSteps(published.steps, steps)) throw new Error("Unexpected published template");
      editor.history.unshift(published);
      editor.published = published;
      knownLatest(editor.process, published);
      announce("Опубликована версия v" + published.version + ".");
    } catch (error) {
      if (signal.aborted) return;
      editor.warning = error.status === 409
        ? "Сервер не принял основу или шаги не изменились. Загрузите версии и проверьте новый черновик."
        : "Публикация не подтверждена. Загрузите версии перед повторной попыткой.";
      announce(editor.warning, "error");
    }
  }

  async function loadRun(id, signal) {
    state.stale = true;
    clearRepair();
    clearComparison();
    const [run, job, evidence, decisions] = await Promise.all([
      api(endpoints(id), signal),
      api(endpoints(id, "/jobs"), signal),
      api(endpoints(id, "/evidence"), signal),
      api(endpoints(id, "/decisions"), signal),
    ]);
    if (run?.id !== id || !Number.isInteger(run.revision) || run.revision < 1) {
      throw new Error("Unexpected run");
    }
    let requirementsDraft = null;
    let requirementsIssue = "";
    if (run.requirementsDraftRequired === true) {
      try {
        requirementsDraft = await api(endpoints(id, "/requirements-draft"), signal);
      } catch (error) {
        if (error.status !== 503) throw error;
        requirementsIssue = "Сервис черновиков требований сейчас недоступен.";
      }
    }
    const matches = (entry) => entry?.runId === id && entry?.revision === run.revision;
    state.stale = Boolean((job && !matches(job)) || (evidence && !matches(evidence.contract))
        || (evidence?.report && !matches(evidence.report)) || (requirementsDraft && !matches(requirementsDraft)));
    const invalidDraft = Boolean(requirementsDraft && !wellFormedSpec(requirementsDraft.spec));
    state.detail = { run, job: state.stale ? null : job, evidence: state.stale ? null : evidence,
      decisions: array(decisions), requirementsDraft: state.stale || invalidDraft ? null : requirementsDraft,
      requirementsIssue: invalidDraft ? "Получен неполный черновик. Обновите карточку." : requirementsIssue,
      invalidDraft };
    el("run-id").value = id;
    if (state.stale) {
      announce("Во время загрузки изменилась ревизия. Нажмите «Обновить».", "error");
      return;
    }
    const candidate = repairCandidate(run, evidence, false);
    const comparisonCandidate = run.revision > 1 && repairCandidate(run, evidence, true);
    if (comparisonCandidate) {
      const current = state.detail;
      render();
      const comparison = await loadComparison(run, evidence.report, comparisonCandidate, signal);
      signal.throwIfAborted();
      if (state.detail === current) current.comparison = comparison;
    } else if (candidate) {
      const current = state.detail;
      current.repair = { message: "Проверяем, есть ли предложение для этого отчёта." };
      render();
      const repair = await loadRepair(run, evidence.report, candidate, signal);
      signal.throwIfAborted();
      if (state.detail === current) current.repair = repair;
    }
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
              badge(node("span", "badge"), runStatus(run)));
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
      if (repairCriterionIds.has(criterion.id)) card.id = "evidence-criterion-" + criterion.id;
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

  const repairCriterionIds = new Set(["AC-3", "AC-7", "AC-8"]);
  const noRepairReasons = new Set([
    "NO_TYPED_CANDIDATE", "EVIDENCE_MISSING", "EVIDENCE_NOT_TRUSTED", "EVIDENCE_IDENTITY_MISMATCH",
    "EVIDENCE_INCOMPLETE_OR_INCONSISTENT", "NO_FAILED_CRITERIA", "UNSUPPORTED_FAILURE_PATTERN",
  ]);

  function repairCandidate(run, evidence, passed) {
    const scope = pilotScope(run.process)?.[0];
    const contract = evidence?.contract;
    const candidate = contract?.pilotCandidate;
    const report = evidence?.report;
    if (!scope || !candidate || (candidate.scope ?? "BACKEND") !== scope || report?.origin !== "CI_TOKEN"
        || report.passed !== passed || typeof contract.commit !== "string" || !sha.test(contract.commit)
        || report.commit !== contract.commit
        || ![contract, report].every((item) => item.runId === run.id && item.revision === run.revision)) return null;

    const direction = candidate.direction ?? null;
    const frontendRole = candidate.frontendRole ?? null;
    if (scope === "FRONTEND" ? direction !== null : direction !== "ASC" && direction !== "DESC") return null;
    if (scope === "BACKEND" ? frontendRole !== null : frontendRole !== "STATUS" && frontendRole !== "ALERT") return null;
    return { scope, commit: contract.commit, direction, frontendRole };
  }

  async function loadRepair(run, report, candidate, signal) {
    let result;
    try {
      result = await api(endpoints(run.id, "/repair-suggestion"), signal);
    } catch (error) {
      signal.throwIfAborted();
      return { message: "Не удалось загрузить предложение. Результаты CI доступны выше.", error: true };
    }
    if (result === null) return null;
    if (result?.runId !== run.id || result.revision !== run.revision || result.candidateCommit !== candidate.commit
        || result.scope !== candidate.scope || (result.originalDirection ?? null) !== candidate.direction
        || (result.originalFrontendRole ?? null) !== candidate.frontendRole) {
      return { message: "Предложение не совпадает с текущей ревизией или коммитом. Обновите карточку.", error: true };
    }
    const suggestion = result.suggestion;
    if (suggestion == null && noRepairReasons.has(result.reason)) {
      return { message: "Для этого отчёта нет предложения по исправлению." };
    }
    if (!suggestion || result.reason !== "REVIEWED_CORRECTION_AVAILABLE") {
      return { message: "Не удалось проверить предложение. Результаты CI доступны выше.", error: true };
    }

    const direction = suggestion.direction ?? null;
    const frontendRole = suggestion.frontendRole ?? null;
    const changes = [];
    const expectedIds = [];
    if (direction !== candidate.direction) {
      if (candidate.direction !== "DESC" || direction !== "ASC") return invalidRepair();
      changes.push(["Сортировка заказов", "DESC → ASC"]);
      expectedIds.push("AC-3");
    }
    if (frontendRole !== candidate.frontendRole) {
      if (candidate.frontendRole !== "ALERT" || frontendRole !== "STATUS") return invalidRepair();
      changes.push(["Роль пустого состояния", "ALERT → STATUS"]);
      expectedIds.push("AC-7", "AC-8");
    }
    const failed = Array.isArray(report.criteria) && report.criteria.filter((criterion) => criterion?.passed === false);
    const matchesExpected = (ids) => Array.isArray(ids) && ids.length === expectedIds.length
      && new Set(ids).size === ids.length && expectedIds.every((id) => ids.includes(id));
    if (!changes.length || !matchesExpected(suggestion.criterionIds) || !failed
        || !matchesExpected(failed.map((criterion) => criterion.id))
        || !failed.every((criterion) => Array.isArray(criterion.tests) && criterion.tests.length > 0
          && criterion.tests.every((test) => test?.status === "FAILED"))) return invalidRepair();

    return { changes, criterionIds: expectedIds, commit: candidate.commit, revision: run.revision };
  }

  function invalidRepair() {
    return { message: "Не удалось проверить предложение. Результаты CI доступны выше.", error: true };
  }

  function clearRepair() {
    el("repair-panel").hidden = true;
    el("repair-status").hidden = true;
    delete el("repair-status").dataset.kind;
    for (const id of ["repair-status", "repair-context"]) el(id).textContent = "";
    for (const id of ["repair-changes", "repair-criteria"]) el(id).replaceChildren();
  }

  function renderRepair(repair) {
    clearRepair();
    if (!repair || state.stale) return;
    if (!repair.changes) {
      const status = el("repair-status");
      status.textContent = repair.message;
      status.dataset.kind = repair.error ? "error" : "info";
      status.hidden = false;
      return;
    }
    el("repair-panel").hidden = false;
    el("repair-context").append(node("span", "", "Ревизия " + repair.revision + " · "),
      node("code", "mono", repair.commit));
    el("repair-changes").replaceChildren(...repair.changes.map(([name, choice]) => {
      const item = node("li");
      item.append(node("strong", "small", name), node("code", "mono small", choice));
      return item;
    }));
    el("repair-criteria").replaceChildren(...repair.criterionIds.map((id) => {
      const link = node("a", "mono", id);
      link.href = "#evidence-criterion-" + id;
      return link;
    }));
  }

  async function loadComparison(run, report, candidate, signal) {
    const beforeRevision = run.revision - 1;
    let result;
    try {
      result = await api(endpoints(run.id, "/repair-comparison") + "?fromRevision=" + beforeRevision, signal);
    } catch (error) {
      signal.throwIfAborted();
      return { message: "Не удалось загрузить сравнение. Результаты CI доступны выше." };
    }
    if (result === null) return null;
    const total = { BACKEND: 3, FRONTEND: 6, FULLSTACK: 9 }[candidate.scope];
    const { beforeCommit, beforePassedCount, afterPassedCount, fixedCriterionIds } = result;
    if (result.runId !== run.id || result.beforeRevision !== beforeRevision
        || result.afterRevision !== run.revision || result.afterCommit !== candidate.commit
        || result.scope !== candidate.scope || typeof beforeCommit !== "string" || !sha.test(beforeCommit)
        || beforeCommit.length !== candidate.commit.length || beforeCommit === candidate.commit
        || !Number.isInteger(beforePassedCount) || beforePassedCount < 0 || beforePassedCount >= total
        || afterPassedCount !== total || !Array.isArray(fixedCriterionIds)
        || fixedCriterionIds.length !== afterPassedCount - beforePassedCount
        || new Set(fixedCriterionIds).size !== fixedCriterionIds.length) return null;

    const firstCriterion = candidate.scope === "FRONTEND" ? 4 : 1;
    const expectedCriteria = new Set(Array.from({ length: total }, (_, offset) => "AC-" + (firstCriterion + offset)));
    const currentCriteria = array(report.criteria);
    if (currentCriteria.length !== total || !currentCriteria.every((criterion) =>
      expectedCriteria.delete(criterion?.id) && criterion.passed === true)) return null;

    const sortFixed = fixedCriterionIds.includes("AC-3");
    const roleFixed = fixedCriterionIds.includes("AC-7") && fixedCriterionIds.includes("AC-8");
    if (fixedCriterionIds.length !== (sortFixed ? 1 : 0) + (roleFixed ? 2 : 0)
        || (sortFixed && candidate.direction !== "ASC") || (roleFixed && candidate.frontendRole !== "STATUS")) return null;

    return { beforeRevision, beforeCommit, beforePassedCount, afterRevision: run.revision,
      afterCommit: candidate.commit, afterPassedCount, fixedCriterionIds };
  }

  function clearComparison() {
    el("comparison-panel").hidden = true;
    el("comparison-status").hidden = true;
    for (const id of ["comparison-status", "comparison-summary", "comparison-commits", "comparison-criteria"]) {
      el(id).replaceChildren();
    }
  }

  function renderComparison(comparison) {
    clearComparison();
    if (!comparison || state.stale) return;
    if (comparison.message) {
      el("comparison-status").textContent = comparison.message;
      el("comparison-status").hidden = false;
      return;
    }
    const { beforeRevision, beforeCommit, beforePassedCount, afterRevision, afterCommit,
      afterPassedCount, fixedCriterionIds } = comparison;
    el("comparison-summary").textContent = "До: " + beforePassedCount + " из " + afterPassedCount
      + " · После: " + afterPassedCount + " из " + afterPassedCount;
    el("comparison-commits").replaceChildren(...[[beforeRevision, beforeCommit], [afterRevision, afterCommit]]
      .map(([revision, commit]) => {
        const item = node("li", "break");
        item.append(node("strong", "small", "Ревизия " + revision), node("code", "mono small", commit));
        return item;
      }));
    el("comparison-criteria").replaceChildren(...fixedCriterionIds.map((id) => {
      const link = node("a", "mono", id);
      link.href = "#evidence-criterion-" + id;
      return link;
    }));
    el("comparison-panel").hidden = false;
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
    const scope = pilotScope(detail.run.process)?.[0];
    if (scope && (!contract?.pilotCandidate || (contract.pilotCandidate.scope ?? "BACKEND") !== scope)) return false;
    return Boolean(report?.passed === true && report.origin === "CI_TOKEN" && sha.test(contract?.commit ?? "")
      && report.commit === contract.commit);
  }

  function wellFormedSpec(spec) {
    const nonblank = (value) => typeof value === "string" && value.trim().length > 0;
    return nonblank(spec?.goal) && Array.isArray(spec.criteria) && Array.isArray(spec.questions)
      && (spec.criteria.length > 0 || spec.questions.length > 0) && spec.questions.every(nonblank)
      && spec.criteria.every((criterion) => nonblank(criterion?.id) && nonblank(criterion.text)
        && Array.isArray(criterion.sourceIds) && criterion.sourceIds.length > 0 && criterion.sourceIds.every(nonblank));
  }

  function coverageKey(text) {
    return text.normalize("NFKC").toLowerCase().replace(/[^\p{L}\p{M}\p{N}]+/gu, " ").trim();
  }

  function renderRequirementsCoverage(request, spec) {
    const linked = (spec?.criteria ?? []).filter(({ sourceIds }) => sourceIds.includes("request"))
      .map(({ id, text }) => ({ id, key: " " + coverageKey(text) + " " }));
    const fragments = spec ? request.split(/[\r\n;]+|(?<=[.!?])\s+/u) : [];
    el("requirements-coverage").replaceChildren(...fragments.flatMap((fragment) => {
      const key = coverageKey(fragment);
      if (!key) return [];
      const matches = linked.filter((criterion) => criterion.key.includes(" " + key + " "));
      const row = node("li");
      row.append(node("p", "criterion-text break", fragment.trim()),
        node("p", matches.length ? "muted small break" : "small break",
          matches.length ? "Точное совпадение: " + matches.map(({ id }) => id).join(", ")
            : "Нет точного совпадения. Проверьте критерии."));
      return [row];
    }));
  }

  function clearRequirements() {
    el("requirements-panel").hidden = true;
    el("requirements-content").hidden = true;
    el("requirements-goal").textContent = "";
    el("requirements-status").textContent = "";
    delete el("requirements-status").dataset.kind;
    el("requirements-coverage").replaceChildren();
    el("requirements-criteria").replaceChildren();
    el("requirements-questions").replaceChildren();
    el("prepare-requirements").hidden = true;
    el("prepare-requirements").disabled = true;
  }

  function requirementsReady(detail) {
    if (detail.run.requirementsDraftRequired !== true) return true;
    const draft = detail.requirementsDraft;
    return Boolean(draft?.runId === detail.run.id && draft.revision === detail.run.revision && wellFormedSpec(draft.spec)
      && draft.spec.criteria.length > 0 && draft.spec.questions.length === 0);
  }

  function renderRequirements(detail, busy) {
    if (detail.run.requirementsDraftRequired !== true) {
      clearRequirements();
      return;
    }
    const draft = state.stale ? null : detail.requirementsDraft;
    const spec = draft?.spec;
    const waiting = detail.run.status === "WAITING_REQUIREMENTS";
    const button = el("prepare-requirements");
    const status = el("requirements-status");
    el("requirements-panel").hidden = false;
    el("requirements-content").hidden = !spec;
    el("requirements-goal").textContent = spec?.goal ?? "";
    button.hidden = !waiting || Boolean(draft);
    button.disabled = busy || state.stale || !waiting || Boolean(draft) || detail.invalidDraft;
    status.dataset.kind = state.stale || detail.requirementsIssue ? "error" : "info";
    if (state.stale) status.textContent = "Обновите карточку перед работой с черновиком.";
    else if (detail.requirementsIssue) status.textContent = detail.requirementsIssue;
    else if (!spec) status.textContent = "Черновик для этой ревизии ещё не подготовлен.";
    else if (spec.questions.length) status.textContent = "Уточните открытые вопросы в новой ревизии требований.";
    else status.textContent = "Черновик сохранён для текущей ревизии. Проверьте критерии перед согласованием.";

    renderRequirementsCoverage(detail.run.request, spec);
    el("requirements-criteria").replaceChildren(...(spec?.criteria.map((criterion) => {
      const row = node("li");
      row.append(node("strong", "mono small break", criterion.id),
        node("p", "criterion-text break", criterion.text),
        node("p", "muted small break", "Источники: " + criterion.sourceIds.join(", ")));
      if (!criterion.sourceIds.includes("request")) {
        row.append(node("p", "small break", "Только из документов. Проверьте, входит ли это в задачу."));
      }
      return row;
    }) ?? []));
    el("requirements-questions").replaceChildren(...(spec?.questions.map((question) => node("li", "break", question)) ?? []));
    if (spec && !spec.criteria.length) {
      el("requirements-criteria").append(node("li", "muted small no-questions", "Критерии пока не сформулированы."));
    }
    if (spec && !spec.questions.length) {
      el("requirements-questions").append(node("li", "muted small no-questions", "Открытых вопросов нет."));
    }
  }

  async function prepareRequirements(id, revision, signal) {
    let prepared;
    try {
      prepared = await api(endpoints(id, "/requirements-draft"), signal, { revision });
    } catch (error) {
      if (signal.aborted || ![429, 502, 503].includes(error.status)) throw error;
      const message = error.status === 503 ? "Анализ требований недоступен. Подключите провайдера чата и эмбеддингов."
        : error.status === 429 ? "Анализатор занят. Повторите попытку позже."
          : "Провайдер не подготовил черновик. Проверьте подключение и повторите.";
      state.detail.requirementsIssue = message;
      announce(message, "error");
      return;
    }
    if (prepared?.runId !== id || prepared.revision !== revision || !wellFormedSpec(prepared.spec)) {
      state.stale = true;
      announce("Не удалось подтвердить черновик для показанной ревизии. Обновите карточку.", "error");
      return;
    }
    await loadRun(id, signal);
    if (!state.stale && state.detail.run.revision === revision && state.detail.requirementsDraft) {
      announce("Черновик требований сохранён.");
    }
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
    badge(el("run-status"), runStatus(run));
    badge(el("job-status"), label(jobs, job?.status, ["Нет задания", ""]));

    const waitingRequirements = run.status === "WAITING_REQUIREMENTS";
    const waitingReview = run.status === "WAITING_REVIEW";
    const ready = reviewReady(detail);
    const draftReady = requirementsReady(detail);
    const mayRevise = waitingRequirements || waitingReview;
    el("approve-requirements").hidden = !waitingRequirements;
    el("approve-review").hidden = !waitingReview;
    el("approve-requirements").disabled = busy || state.stale || !waitingRequirements || !draftReady;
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
    else if (waitingRequirements && !draftReady) hint = "Согласование доступно после подготовки критериев без открытых вопросов.";
    else if (waitingRequirements) hint = "Согласование относится только к показанной ревизии.";
    else if (waitingReview && job?.status !== "SUCCEEDED") hint = "Дождитесь подготовки проверок и обновите карточку.";
    else if (waitingReview && !ready) hint = "Для подтверждения нужен успешный отчёт CI для привязанного коммита.";
    else if (waitingReview) hint = "Подтвердите ревью вручную после проверки показанных данных.";
    else if (run.status === "SIMULATION_COMPLETE" && run.evidenceRequired === true) {
      hint = "Ревью зарегистрировано на проверенном SHA. Публикация черновика остаётся отдельным действием.";
    } else if (run.status === "SIMULATION_COMPLETE") hint = "Симуляция завершена. Код не публиковался.";
    el("action-hint").textContent = hint;
    renderRequirements(detail, busy);
    renderEvidence(evidence);
    renderRepair(busy && detail.repair?.changes ? null : detail.repair);
    renderComparison(busy ? null : detail.comparison);
    renderDecisions(decisions);
  }

  function render() {
    const busy = Boolean(operation);
    el("login").hidden = state.connected || !accessModeKnown || (localOperator && busy);
    el("workspace").hidden = !state.connected;
    el("workspace").setAttribute("aria-busy", String(busy));
    el("token-label").hidden = localOperator;
    el("token").hidden = localOperator;
    el("token-help").hidden = localOperator;
    el("token").required = !localOperator;
    el("token").disabled = busy || localOperator;
    el("connect").textContent = localOperator ? "Открыть панель" : "Подключиться";
    el("connect").disabled = busy || !accessModeKnown;
    el("disconnect").hidden = !state.token;
    el("session-state").textContent = state.connected ? (localOperator ? "Локальный режим" : "Подключено")
      : state.token ? "Проверка доступа" : "Не подключено";
    el("session-state").classList.toggle("active", state.connected);
    if (!state.connected) return;

    const template = state.templates.find((entry) => entry.process === el("process").value);
    const missingBuiltin = builtins.some((builtin) => !state.templates.some((entry) => entry.process === builtin.process));
    el("process").disabled = busy || !state.templates.length;
    el("open-template-editor").disabled = busy || !template;
    el("request").disabled = busy;
    const mayRequireDraft = template?.steps?.includes("REQUIREMENTS_APPROVAL") === true;
    const canUseRag = mayRequireDraft && state.ragAvailable;
    if (!canUseRag) el("require-rag-draft").checked = false;
    el("require-rag-draft").disabled = busy || !canUseRag;
    el("require-rag-hint").textContent = !mayRequireDraft
      ? "Доступно только для шаблонов с согласованием требований."
      : canUseRag
        ? "Согласование этой задачи потребует черновика без открытых вопросов."
        : "RAG не настроен на сервере. Можно запустить задачу с ручным ТЗ.";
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
    renderTemplateEditor(busy);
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

  function resetProjectMemory() {
    editingMemoryRule = null;
    el("memory-form").reset();
    el("memory-enabled").disabled = true;
    el("memory-cancel").hidden = true;
  }

  async function loadProjectMemory(signal) {
    const rules = array(await api("/api/project-memory", signal));
    el("memory-content").hidden = false;
    const entries = rules.map((rule) => {
      const row = node("li", "form-stack");
      row.append(node("strong", null, rule.guidance),
        node("p", "muted small", (rule.enabled ? "Активно" : "Выключено") + " · v" + rule.version
          + " · " + rule.source));
      const actions = node("div", "button-row");
      const edit = node("button", "button secondary", "Изменить");
      edit.type = "button";
      edit.addEventListener("click", () => {
        if (operation) return;
        editingMemoryRule = rule;
        el("memory-guidance").value = rule.guidance;
        el("memory-source").value = rule.source;
        el("memory-enabled").disabled = false;
        el("memory-enabled").checked = rule.enabled;
        el("memory-cancel").hidden = false;
        el("memory-guidance").focus();
      });
      const history = node("button", "button subtle", "История");
      history.type = "button";
      history.addEventListener("click", () => perform(async (historySignal) => {
        const versions = array(await api("/api/project-memory/" + encodeURIComponent(rule.id), historySignal));
        el("memory-history").replaceChildren(...versions.map((version) => node("li", "muted small",
          "v" + version.version + " · " + (version.enabled ? "активно" : "выключено") + " · "
          + version.guidance + " · " + version.source + " · " + version.operator + " · " + version.confirmedAt)));
        el("memory-history-title").hidden = false;
      }, "Читаем историю правила…"));
      actions.append(edit, history);
      row.append(actions);
      return row;
    });
    if (!entries.length) entries.push(node("li", "muted small", "Подтверждённых правил пока нет."));
    el("memory-list").replaceChildren(...entries);
  }

  resetProjectMemory();
  el("memory-load").addEventListener("click", () => perform(loadProjectMemory, "Читаем правила проекта…"));
  el("memory-cancel").addEventListener("click", resetProjectMemory);
  el("memory-form").addEventListener("submit", (event) => {
    event.preventDefault();
    const rule = editingMemoryRule;
    const guidance = el("memory-guidance").value.trim();
    const source = el("memory-source").value.trim();
    if (!guidance || !source) return;
    const enabled = el("memory-enabled").checked;
    perform(async (signal) => {
      await api("/api/project-memory" + (rule ? "/" + encodeURIComponent(rule.id) : ""), signal,
        { version: rule?.version ?? 0, guidance, source, enabled });
      resetProjectMemory();
      el("memory-history").replaceChildren();
      el("memory-history-title").hidden = true;
      await loadProjectMemory(signal);
    }, "Сохраняем правило…", "Правило сохранено для новых задач и ревизий.");
  });

  function connectOverview() {
    return perform(async (signal) => {
      await loadOverview(signal);
      state.connected = true;
      void pollAutonomous();
    }, "Открываем панель…", localOperator ? "" : "Подключено.");
  }

  async function discoverAccessMode() {
    try {
      const response = await fetch("/operator/access-mode", { cache: "no-store", credentials: "omit",
        redirect: "error", signal: AbortSignal.timeout(5000) });
      localOperator = response.ok && (await response.json()).localOperator === true;
    } catch {
      localOperator = false;
    }
    accessModeKnown = true;
    render();
    if (localOperator) await connectOverview();
  }

  el("connect-form").addEventListener("submit", (event) => {
    event.preventDefault();
    if (operation || !accessModeKnown) return;
    if (localOperator) {
      void connectOverview();
      return;
    }
    const token = el("token").value.trim();
    el("token").value = "";
    if (!/^[A-Za-z0-9_-]{32,128}$/.test(token)) {
      announce("Введите токен оператора: 32–128 латинских букв, цифр, дефисов или подчёркиваний.", "error");
      return;
    }
    state.token = token;
    void connectOverview();
  });

  el("disconnect").addEventListener("click", () => {
    cleanup("Сессия завершена.");
    el("token").focus();
  });
  el("reload").addEventListener("click", () => perform(async (signal) => {
    const id = getId(el("run-id").value) || state.detail?.run.id;
    const editing = state.editor?.process;
    await loadOverview(signal);
    if (editing) await loadTemplateEditor(editing, signal);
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

  el("process").addEventListener("change", () => {
    el("require-rag-draft").checked = false;
    if (state.editor && state.editor.process !== el("process").value) clearTemplateEditor();
    render();
  });
  el("open-template-editor").addEventListener("click", () => {
    if (el("open-template-editor").disabled) return;
    const process = el("process").value;
    if (state.editor?.process === process) {
      el("close-template-editor").focus();
      return;
    }
    perform((signal) => loadTemplateEditor(process, signal), "Загружаем версии шаблона…");
  });
  el("close-template-editor").addEventListener("click", () => {
    if (operation) return;
    clearTemplateEditor();
    render();
    el("open-template-editor").focus();
  });
  el("reload-template-editor").addEventListener("click", () => {
    if (!state.editor || operation) return;
    const process = state.editor.process;
    perform((signal) => loadTemplateEditor(process, signal), "Загружаем версии шаблона…", "Версии шаблона обновлены.");
  });
  el("template-requirements-approval").addEventListener("change", (event) => {
    if (!state.editor || event.currentTarget.disabled) return;
    state.editor.requirements = event.currentTarget.checked;
    render();
  });
  el("template-ux-check").addEventListener("change", (event) => {
    if (!state.editor || event.currentTarget.disabled) return;
    state.editor.ux = event.currentTarget.checked;
    render();
  });
  el("publish-template").addEventListener("click", () => {
    if (!state.editor || el("publish-template").disabled) return;
    perform(publishTemplate, "Публикуем новую версию…");
  });
  el("start-form").addEventListener("submit", (event) => {
    event.preventDefault();
    if (el("start-run").disabled) return;
    const process = el("process").value;
    const request = el("request").value.trim();
    if (!request || !state.templates.some((item) => item.process === process)) {
      announce("Выберите опубликованный шаблон и заполните требования.", "error");
      return;
    }
    const rag = el("require-rag-draft");
    const payload = { process, request };
    if (rag.checked && !rag.disabled) payload.requirementsDraftRequired = true;
    startNotice("Создаём запуск…", "working");
    perform(async (signal) => {
      const previousStale = state.stale;
      try {
        await mutate("/api/runs", payload, signal, null, "Запуск создан.");
        if (!signal.aborted) {
          rag.checked = false;
          startNotice("");
        }
      } catch (error) {
        if (signal.aborted) throw error;
        if (error.status === 503 && payload.requirementsDraftRequired) {
          state.stale = previousStale;
          state.ragAvailable = false;
          const message = "RAG сейчас недоступен. Нажмите «Запустить» ещё раз, чтобы использовать ручное ТЗ.";
          startNotice(message, "error");
          announce(message, "error");
        } else {
          startNotice(failureMessage(error), "error");
          throw error;
        }
      }
    }, "Создаём запуск…");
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

  el("prepare-requirements").addEventListener("click", () => {
    if (!state.detail || el("prepare-requirements").disabled) return;
    const { id, revision } = state.detail.run;
    perform((signal) => prepareRequirements(id, revision, signal), "Готовим черновик требований…");
  });
  el("approve-requirements").addEventListener("click", () => approve("APPROVE_REQUIREMENTS"));
  el("approve-review").addEventListener("click", () => approve("APPROVE_REVIEW"));
  window.addEventListener("pagehide", () => cleanup());
  window.addEventListener("pageshow", (event) => { if (event.persisted) void discoverAccessMode(); });
  render();
  void discoverAccessMode();
})();
