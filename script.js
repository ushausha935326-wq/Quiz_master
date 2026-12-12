const state = {
  sessionId: null,
  category: "java",
  categoryName: "Java Programming",
  questions: [],
  answers: [],
  index: 0,
  seconds: 0,
  timer: null,
  submitted: false,
  starting: false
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

// Home: category selection
document.querySelectorAll(".category").forEach((card) => {
  card.addEventListener("click", () => {
    document.querySelectorAll(".category").forEach((c) => {
      const selected = c === card;
      c.classList.toggle("selected", selected);
      c.setAttribute("aria-pressed", String(selected));
    });
    state.category = card.dataset.category;
    state.categoryName = card.dataset.name;
  });
});

$("startBtn").dataset.label = $("startBtn").textContent.trim();
$("submitBtn").dataset.label = "Submit Quiz";

$("startBtn").addEventListener("click", startQuiz);
$("prevBtn").addEventListener("click", () => goTo(state.index - 1));
$("nextBtn").addEventListener("click", () => goTo(state.index + 1));
$("submitBtn").addEventListener("click", () => submitQuiz(false));
$("restartBtn").addEventListener("click", startQuiz);
$("homeBtn").addEventListener("click", returnHome);

async function startQuiz() {
  if (state.starting) return;
  state.starting = true;
  clearInterval(state.timer);
  const button = $("startBtn");
  setBusy(button, true, "Starting...");
  try {
    const session = await api("/api/start", {
      method: "POST",
      body: JSON.stringify({ category: state.category })
    });
    const data = await api("/api/questions?sessionId=" + encodeURIComponent(session.sessionId));

    state.sessionId = session.sessionId;
    state.questions = data.questions;
    state.answers = new Array(data.questions.length).fill(null);
    state.index = 0;
    state.seconds = session.duration;
    state.submitted = false;
    $("submitBtn").disabled = false;
    $("submitBtn").textContent = $("submitBtn").dataset.label;

    $("qCategory").textContent = state.categoryName;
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
  const number = state.index + 1;
  const total = state.questions.length;

  $("qLabel").textContent = `Question ${String(number).padStart(2, "0")} / ${total}`;
  $("qText").textContent = question.question;
  $("progressLabel").textContent = `${number} / ${total}`;
  $("progressFill").style.width = (number / total) * 100 + "%";

  const list = $("options");
  list.replaceChildren();
  question.options.forEach((option, i) => {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "option" + (chosen === i ? " selected" : "");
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
}

function selectAnswer(index) {
  if (state.submitted) return;
  state.answers[state.index] = index;
  renderQuestion();
}

function startTimer() {
  updateTimer();
  state.timer = setInterval(() => {
    state.seconds--;
    if (state.seconds <= 0) {
      state.seconds = 0;
      updateTimer();
      submitQuiz(true);
      return;
    }
    updateTimer();
  }, 1000);
}

function updateTimer() {
  const minutes = String(Math.floor(state.seconds / 60)).padStart(2, "0");
  const seconds = String(state.seconds % 60).padStart(2, "0");
  const display = $("timer");
  display.textContent = `${minutes}:${seconds}`;
  display.classList.toggle("low", state.seconds <= 30);
}

async function submitQuiz(auto) {
  if (state.submitted) return;
  state.submitted = true;
  clearInterval(state.timer);
  $("prevBtn").disabled = true;
  $("nextBtn").disabled = true;
  $("submitBtn").disabled = true;
  $("submitBtn").textContent = "Submitting...";

  try {
    await api("/api/submit", {
      method: "POST",
      body: JSON.stringify({ sessionId: state.sessionId, answers: state.answers })
    });
    const result = await api("/api/result?sessionId=" + encodeURIComponent(state.sessionId));
    renderResult(result);
    show("result");
  } catch (error) {
    showError(error.message);
    state.submitted = false;
    $("submitBtn").disabled = false;
    $("submitBtn").textContent = $("submitBtn").dataset.label;
  }
}

function renderResult(result) {
  $("scorePct").textContent = result.percentage + "%";
  $("scorePoints").textContent = result.score + " points";
  $("statTotal").textContent = result.total;
  $("statCorrect").textContent = result.correct;
  $("statIncorrect").textContent = result.incorrect;
  $("statUnanswered").textContent = result.unanswered;
  $("performance").textContent = result.message;
}

function returnHome() {
  clearInterval(state.timer);
  state.submitted = false;
  $("submitBtn").disabled = false;
  $("submitBtn").textContent = $("submitBtn").dataset.label;
  show("home");
}
