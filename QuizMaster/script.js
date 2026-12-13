const LEVELS = {
  easy: { label: "Easy", per: 30 },
  medium: { label: "Medium", per: 45 },
  hard: { label: "Hard", per: 60 }
};

const state = {
  sessionId: null,
  category: "java",
  categoryName: "Java Programming",
  difficulty: "easy",
  questions: [],
  answers: [],
  questionTimes: [],
  expired: [],
  index: 0,
  totalLeft: 0,
  perQuestion: 30,
  duration: 300,
  timer: null,
  submitted: false,
  starting: false,
  review: null
};

const $ = (id) => document.getElementById(id);
let toastTimer = null;

async function api(path, options = {}) {
  const response = await fetch(path, {
    ...options,
    headers: { "Content-Type": "application/json", ...(options.headers || {}) }
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(data.error || "Request failed. Please try again.");
  return data;
}

function show(view) {
  ["home", "quiz", "result"].forEach((v) => { $(v).hidden = v !== view; });
  window.scrollTo(0, 0);
}

function showError(message) {
  const toast = $("toast");
  toast.textContent = message;
  toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { toast.hidden = true; }, 4000);
}

function setBusy(button, busy, label) {
  button.disabled = busy;
  button.textContent = busy ? label : button.dataset.label;
}

function formatTime(seconds) {
  const safe = Math.max(0, seconds);
  return String(Math.floor(safe / 60)).padStart(2, "0") + ":" + String(safe % 60).padStart(2, "0");
}

function updateStartSummary() {
  const level = LEVELS[state.difficulty];
  $("headerLevel").textContent = level.label;
  $("levelNote").textContent = level.label + " · " + level.per + "s per question";
  $("startSummary").textContent = state.categoryName + " · " + level.label + " · 10 questions";
}

document.querySelectorAll(".category").forEach((card) => {
  card.addEventListener("click", () => {
    document.querySelectorAll(".category").forEach((c) => {
      const selected = c === card;
      c.classList.toggle("selected", selected);
      c.setAttribute("aria-pressed", String(selected));
    });
    state.category = card.dataset.category;
    state.categoryName = card.dataset.name;
    updateStartSummary();
  });
});

document.querySelectorAll(".difficulty").forEach((card) => {
  card.addEventListener("click", () => {
    document.querySelectorAll(".difficulty").forEach((c) => {
      const selected = c === card;
      c.classList.toggle("selected", selected);
      c.setAttribute("aria-pressed", String(selected));
    });
    state.difficulty = card.dataset.difficulty;
    updateStartSummary();
  });
});

$("startBtn").dataset.label = $("startBtn").textContent.trim();
$("submitBtn").dataset.label = "Submit Quiz";

$("startBtn").addEventListener("click", startQuiz);
$("prevBtn").addEventListener("click", () => goTo(state.index - 1));
$("nextBtn").addEventListener("click", () => goTo(state.index + 1));
$("submitBtn").addEventListener("click", openConfirmation);
$("cancelSubmit").addEventListener("click", closeConfirmation);
$("confirmSubmit").addEventListener("click", () => { closeConfirmation(); submitQuiz(); });
$("restartBtn").addEventListener("click", startQuiz);
$("homeBtn").addEventListener("click", returnHome);

async function startQuiz() {
  if (state.starting) return;
  state.starting = true;
  clearInterval(state.timer);
  closeConfirmation();
  const button = $("startBtn");
  setBusy(button, true, "Starting...");
  try {
    const session = await api("/api/start", {
      method: "POST",
      body: JSON.stringify({ category: state.category, difficulty: state.difficulty })
    });
    const data = await api("/api/questions?sessionId=" + encodeURIComponent(session.sessionId));

    state.sessionId = session.sessionId;
    state.questions = data.questions;
    state.answers = new Array(data.questions.length).fill(null);
    state.questionTimes = new Array(data.questions.length).fill(session.perQuestion);
    state.expired = new Array(data.questions.length).fill(false);
    state.index = 0;
    state.duration = session.duration;
    state.perQuestion = session.perQuestion;
    state.totalLeft = session.duration;
    state.submitted = false;
    state.review = null;

    $("submitBtn").disabled = false;
    $("submitBtn").textContent = $("submitBtn").dataset.label;
    $("qCategory").textContent = state.categoryName;
    $("qChip").textContent = LEVELS[state.difficulty].label;
    show("quiz");
    renderQuestion();
    startTimer();
  } catch (error) {
    showError(error.message);
  } finally {
    setBusy(button, false);
    state.starting = false;
  }
}

function goTo(index) {
  if (state.submitted || index < 0 || index >= state.questions.length) return;
  state.index = index;
  renderQuestion();
}

function renderQuestion() {
  const question = state.questions[state.index];
  const chosen = state.answers[state.index];
  const expired = state.expired[state.index];
  const number = state.index + 1;
  const total = state.questions.length;

  $("qLabel").textContent = "Question " + String(number).padStart(2, "0") + " / " + total;
  $("qNumber").textContent = "Question " + String(number).padStart(2, "0");
  $("qText").textContent = question.question;
  $("questionNote").hidden = !expired;
  $("progressLabel").textContent = number + " / " + total;
  $("progressFill").style.width = (number / total) * 100 + "%";

  const unanswered = state.answers.filter((answer) => answer === null).length;
  $("unansweredLabel").textContent = unanswered + " unanswered";

  const nav = $("questionNav");
  nav.replaceChildren();
  for (let i = 0; i < total; i++) {
    const item = document.createElement("button");
    item.type = "button";
    item.className = "nav-num";
    if (state.expired[i]) item.classList.add("expired");
    else if (state.answers[i] !== null) item.classList.add("answered");
    else item.classList.add("pending");
    if (i === state.index) item.classList.add("current");
    item.textContent = String(i + 1);
    item.disabled = state.submitted;
    item.addEventListener("click", () => goTo(i));
    nav.appendChild(item);
  }

  const list = $("options");
  list.replaceChildren();
  question.options.forEach((option, i) => {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "option" + (chosen === i ? " selected" : "");
    button.disabled = state.submitted || expired;
    button.setAttribute("aria-pressed", String(chosen === i));

    const key = document.createElement("span");
    key.className = "opt-key";
    key.textContent = "ABCD"[i];
    const text = document.createElement("span");
    text.className = "opt-text";
    text.textContent = option;

    button.append(key, text);
    button.addEventListener("click", () => selectAnswer(i));
    list.appendChild(button);
  });

  $("prevBtn").disabled = state.index === 0 || state.submitted;
  $("nextBtn").disabled = state.index === total - 1 || state.submitted;
  updateTimers();

  const card = $("questionCard");
  card.classList.remove("swap");
  void card.offsetWidth;
  card.classList.add("swap");
}

function selectAnswer(index) {
  if (state.submitted || state.expired[state.index]) return;
  state.answers[state.index] = index;
  renderQuestion();
}

function startTimer() {
  clearInterval(state.timer);
  updateTimers();
  state.timer = setInterval(() => {
    if (state.submitted) return;
    state.totalLeft = Math.max(0, state.totalLeft - 1);
    if (!state.expired[state.index] && state.questionTimes[state.index] > 0) {
      state.questionTimes[state.index]--;
    }
    updateTimers();
    if (state.totalLeft <= 0) {
      submitQuiz();
      return;
    }
    if (!state.expired[state.index] && state.questionTimes[state.index] <= 0) {
      state.expired[state.index] = true;
      advanceAfterExpiry();
    }
  }, 1000);
}

function advanceAfterExpiry() {
  let next = state.index + 1;
  while (next < state.questions.length && state.expired[next]) next++;
  if (next >= state.questions.length) {
    submitQuiz();
    return;
  }
  state.index = next;
  renderQuestion();
}

function updateTimers() {
  const total = $("totalTimer");
  total.textContent = formatTime(state.totalLeft);
  total.parentElement.classList.toggle("low", state.totalLeft <= 30);

  const left = state.expired[state.index] ? 0 : state.questionTimes[state.index];
  const question = $("questionTimer");
  question.textContent = formatTime(left);
  question.parentElement.classList.toggle("low", left <= 10);

  const fill = $("qTimeFill");
  fill.style.width = (state.perQuestion ? (left / state.perQuestion) * 100 : 0) + "%";
  fill.classList.toggle("low", left <= 10);
}

function openConfirmation() {
  if (state.submitted) return;
  const unanswered = state.answers.filter((answer) => answer === null).length;
  $("confirmText").textContent = unanswered
    ? "You have " + unanswered + " unanswered question" + (unanswered === 1 ? "" : "s") + ". Once submitted, answers cannot be changed."
    : "All questions are answered. Once submitted, answers cannot be changed.";
  $("confirmModal").hidden = false;
  $("confirmSubmit").focus();
}

function closeConfirmation() {
  $("confirmModal").hidden = true;
}

async function submitQuiz() {
  if (state.submitted) return;
  state.submitted = true;
  clearInterval(state.timer);
  $("prevBtn").disabled = true;
  $("nextBtn").disabled = true;
  $("submitBtn").disabled = true;
  $("submitBtn").textContent = "Submitting...";
  document.querySelectorAll(".option, .nav-num").forEach((button) => { button.disabled = true; });

  try {
    await api("/api/submit", {
      method: "POST",
      body: JSON.stringify({ sessionId: state.sessionId, answers: state.answers })
    });
    const result = await api("/api/result?sessionId=" + encodeURIComponent(state.sessionId));
    state.review = result;
    renderResult(result);
    show("result");
  } catch (error) {
    showError(error.message);
    state.submitted = false;
    $("prevBtn").disabled = state.index === 0;
    $("nextBtn").disabled = state.index === state.questions.length - 1;
    $("submitBtn").disabled = false;
    $("submitBtn").textContent = $("submitBtn").dataset.label;
    document.querySelectorAll(".option, .nav-num").forEach((button) => { button.disabled = false; });
  }
}

function renderResult(result) {
  $("scorePct").textContent = result.percentage + "%";
  $("scoreMarks").textContent = result.marks + " / " + result.maxMarks + " marks";
  $("statTotal").textContent = result.total;
  $("statCorrect").textContent = result.correct;
  $("statIncorrect").textContent = result.incorrect;
  $("statUnanswered").textContent = result.unanswered;
  $("statMarks").textContent = result.marks;
  $("statTime").textContent = formatTime(result.timeTaken);
  $("performance").textContent = result.message;
  $("reviewNote").textContent = result.correct + " of " + result.total + " correct";

  $("barCorrect").style.width = (result.correct / result.total) * 100 + "%";
  $("barIncorrect").style.width = (result.incorrect / result.total) * 100 + "%";
  $("barUnanswered").style.width = (result.unanswered / result.total) * 100 + "%";

  const list = $("reviewList");
  list.replaceChildren();
  result.review.forEach((item) => {
    const card = document.createElement("article");
    card.className = "review-item " + item.status;

    const top = document.createElement("div");
    top.className = "review-top";
    const num = document.createElement("span");
    num.className = "review-num";
    num.textContent = "QUESTION " + String(item.index + 1).padStart(2, "0");
    const badge = document.createElement("span");
    badge.className = "badge " + item.status;
    badge.textContent = item.status === "unanswered" ? "Not answered" : item.status;
    top.append(num, badge);

    const question = document.createElement("p");
    question.className = "review-question";
    question.textContent = item.question;

    const grid = document.createElement("div");
    grid.className = "review-grid";
    grid.append(
      field("Your answer", item.selectedText),
      field("Correct answer", item.correctText),
      field("Marks", item.marks === 1 ? "1/1 earned" : "0/1 · 1 lost"),
      field("Status", badge.textContent)
    );

    const explanation = document.createElement("p");
    explanation.className = "review-explanation";
    explanation.textContent = "Why: " + item.explanation;

    card.append(top, question, grid, explanation);
    list.appendChild(card);
  });
}

function field(label, value) {
  const wrapper = document.createElement("div");
  wrapper.className = "review-field";
  const caption = document.createElement("span");
  caption.textContent = label;
  const text = document.createElement("strong");
  text.textContent = value;
  wrapper.append(caption, text);
  return wrapper;
}

function returnHome() {
  clearInterval(state.timer);
  state.submitted = false;
  closeConfirmation();
  $("submitBtn").disabled = false;
  $("submitBtn").textContent = $("submitBtn").dataset.label;
  updateStartSummary();
  show("home");
}
