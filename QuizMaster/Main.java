import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * QuizMaster - a small quiz server built only with the Java standard library.
 * Correct answers never leave this file; the browser only receives questions and options.
 */
public class Main {
    static final int DURATION = 300; // seconds
    static final int POINTS_PER_QUESTION = 10;
    static final Path ROOT = Path.of("").toAbsolutePath();

    static final Map<String, List<Question>> QUESTIONS = buildQuestions();
    static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
        server.createContext("/", Main::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("QuizMaster is running at http://localhost:8080");
    }

    // ---------- Routing ----------

    static void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();

            if (path.startsWith("/api/")) {
                handleApi(exchange, path, method);
            } else if ("GET".equals(method)) {
                serveFile(exchange, path);
            } else {
                sendJson(exchange, 405, error("Method not allowed"));
            }
        } catch (Exception e) {
            sendJson(exchange, 400, error("Bad request: " + e.getMessage()));
        }
    }

    static void handleApi(HttpExchange exchange, String path, String method) throws IOException {
        if (path.equals("/api/start") && method.equals("POST")) {
            start(exchange);
        } else if (path.equals("/api/questions") && method.equals("GET")) {
            sendQuestions(exchange);
        } else if (path.equals("/api/submit") && method.equals("POST")) {
            submit(exchange);
        } else if (path.equals("/api/result") && method.equals("GET")) {
            sendResult(exchange);
        } else {
            sendJson(exchange, 404, error("Unknown endpoint"));
        }
    }

    // ---------- API endpoints ----------

    static void start(HttpExchange exchange) throws IOException {
        Map<String, Object> request = Json.asObject(Json.parse(readBody(exchange)));
        String category = Json.text(request.get("category"));
        if (!QUESTIONS.containsKey(category)) {
            sendJson(exchange, 400, error("Unknown category"));
            return;
        }

        Session session = new Session(category);
        SESSIONS.put(session.id, session);
        sendJson(exchange, 200, "{\"sessionId\":" + Json.quote(session.id)
                + ",\"questionCount\":" + QUESTIONS.get(category).size()
                + ",\"duration\":" + DURATION + "}");
    }

    // Only question text and options are sent. Correct answers stay on the server.
    static void sendQuestions(HttpExchange exchange) throws IOException {
        Session session = findSession(exchange);
        if (session == null) {
            sendJson(exchange, 404, error("Session not found"));
            return;
        }

        List<Question> questions = QUESTIONS.get(session.category);
        StringBuilder json = new StringBuilder("{\"questions\":[");
        for (int i = 0; i < questions.size(); i++) {
            if (i > 0) json.append(",");
            Question question = questions.get(i);
            json.append("{\"index\":").append(i)
                    .append(",\"question\":").append(Json.quote(question.text))
                    .append(",\"options\":[");
            for (int j = 0; j < question.options.length; j++) {
                if (j > 0) json.append(",");
                json.append(Json.quote(question.options[j]));
            }
            json.append("]}");
        }
        sendJson(exchange, 200, json.append("]}").toString());
    }

    static void submit(HttpExchange exchange) throws IOException {
        Map<String, Object> request = Json.asObject(Json.parse(readBody(exchange)));
        String id = Json.text(request.get("sessionId"));
        Session session = id == null ? null : SESSIONS.get(id);
        if (session == null) {
            sendJson(exchange, 404, error("Session not found"));
            return;
        }
        if (session.submitted) {
            sendJson(exchange, 409, error("Quiz already submitted"));
            return;
        }

        List<Object> answers = Json.asArray(request.get("answers"));
        int count = QUESTIONS.get(session.category).size();
        if (answers.size() != count) {
            sendJson(exchange, 400, error("Expected " + count + " answers"));
            return;
        }
        for (int i = 0; i < count; i++) {
            Object value = answers.get(i);
            if (value == null) continue;
            if (!(value instanceof Long) || (Long) value < 0 || (Long) value > 3) {
                sendJson(exchange, 400, error("Invalid answer for question " + (i + 1)));
                return;
            }
            session.answers.put(i, ((Long) value).intValue());
        }
        session.submitted = true;
        sendJson(exchange, 200, "{\"success\":true}");
    }

    static void sendResult(HttpExchange exchange) throws IOException {
        Session session = findSession(exchange);
        if (session == null) {
            sendJson(exchange, 404, error("Session not found"));
            return;
        }
        if (!session.submitted) {
            sendJson(exchange, 409, error("Quiz not submitted yet"));
            return;
        }

        List<Question> questions = QUESTIONS.get(session.category);
        int correct = 0, incorrect = 0, unanswered = 0;
        for (int i = 0; i < questions.size(); i++) {
            Integer answer = session.answers.get(i);
            if (answer == null) unanswered++;
            else if (answer == questions.get(i).correct) correct++;
            else incorrect++;
        }

        int total = questions.size();
        int percentage = Math.round(correct * 100f / total);
        sendJson(exchange, 200, "{\"total\":" + total
                + ",\"correct\":" + correct
                + ",\"incorrect\":" + incorrect
                + ",\"unanswered\":" + unanswered
                + ",\"score\":" + correct * POINTS_PER_QUESTION
                + ",\"percentage\":" + percentage
                + ",\"message\":" + Json.quote(performanceMessage(percentage)) + "}");
    }

    static String performanceMessage(int percentage) {
        if (percentage >= 90) return "Outstanding performance — you have mastered this topic.";
        if (percentage >= 70) return "Great work! You have a solid understanding of the topic.";
        if (percentage >= 50) return "Good effort. A little more practice will make a difference.";
        return "Keep practicing — review the topic and try again.";
    }

    // ---------- Helpers ----------

    static Session findSession(HttpExchange exchange) {
        String id = parameter(exchange, "sessionId");
        return id == null ? null : SESSIONS.get(id);
    }

    static String parameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && parts[0].equals(name)) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    static void serveFile(HttpExchange exchange, String path) throws IOException {
        String name = switch (path) {
            case "/", "/index.html" -> "index.html";
            case "/style.css" -> "style.css";
            case "/script.js" -> "script.js";
            default -> null;
        };
        if (name == null) {
            sendJson(exchange, 404, error("Not found"));
            return;
        }

        Path file = ROOT.resolve(name);
        if (!Files.exists(file)) {
            sendJson(exchange, 404, error("Missing file: " + name));
            return;
        }

        String type = name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".js") ? "application/javascript; charset=utf-8"
                : "text/html; charset=utf-8";
        byte[] data = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, data.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(data);
        }
    }

    static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, data.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(data);
        }
    }

    static String error(String message) {
        return "{\"error\":" + Json.quote(message) + "}";
    }

    // ---------- Data ----------

    static Map<String, List<Question>> buildQuestions() {
        Map<String, List<Question>> all = new LinkedHashMap<>();
        all.put("java", List.of(
                new Question("Which keyword declares a constant value in Java?", 0, "final", "const", "static", "immutable"),
                new Question("What is the size of an int in Java?", 1, "16 bits", "32 bits", "64 bits", "Platform dependent"),
                new Question("Which of these is not a primitive type in Java?", 2, "boolean", "byte", "String", "char"),
                new Question("What does JVM stand for?", 0, "Java Virtual Machine", "Java Variable Manager", "Joint Virtual Module", "Java Verified Methods"),
                new Question("Which method is the entry point of a Java application?", 1, "start()", "main()", "run()", "init()"),
                new Question("What is the default value of a boolean instance variable?", 1, "true", "false", "null", "0"),
                new Question("Which collection stores key-value pairs?", 2, "List", "Set", "Map", "Queue"),
                new Question("Which operator performs logical AND in Java?", 0, "&&", "!", "^", "?:"),
                new Question("What happens when an integer is divided by zero in Java?", 1, "Returns infinity", "Throws ArithmeticException", "Returns 0", "Compilation error"),
                new Question("Which keyword is used to create a new object?", 1, "create", "new", "make", "instance")
        ));
        all.put("gk", List.of(
                new Question("What is the capital of Japan?", 0, "Tokyo", "Kyoto", "Osaka", "Seoul"),
                new Question("Which planet is known as the Red Planet?", 1, "Venus", "Mars", "Jupiter", "Mercury"),
                new Question("How many continents are there on Earth?", 2, "Five", "Six", "Seven", "Eight"),
                new Question("Who wrote the play Hamlet?", 1, "Charles Dickens", "William Shakespeare", "Jane Austen", "Mark Twain"),
                new Question("What is the largest ocean on Earth?", 3, "Atlantic Ocean", "Indian Ocean", "Arctic Ocean", "Pacific Ocean"),
                new Question("Which gas do plants absorb from the atmosphere?", 1, "Oxygen", "Carbon dioxide", "Nitrogen", "Hydrogen"),
                new Question("In which year did World War II end?", 2, "1918", "1939", "1945", "1950"),
                new Question("What is the chemical symbol for gold?", 1, "Ag", "Au", "Gd", "Go"),
                new Question("Which is the largest mammal on Earth?", 1, "Elephant", "Blue whale", "Giraffe", "Great white shark"),
                new Question("How many colours are there in a rainbow?", 2, "Five", "Six", "Seven", "Eight")
        ));
        all.put("cs", List.of(
                new Question("What does CPU stand for?", 0, "Central Processing Unit", "Computer Personal Unit", "Central Program Utility", "Core Processing Unit"),
                new Question("Which data structure follows LIFO order?", 1, "Queue", "Stack", "Tree", "Heap"),
                new Question("What is the time complexity of binary search?", 1, "O(n)", "O(log n)", "O(n^2)", "O(1)"),
                new Question("Which protocol delivers web pages to a browser?", 1, "FTP", "HTTP", "SMTP", "UDP"),
                new Question("What does RAM stand for?", 1, "Read Access Memory", "Random Access Memory", "Rapid Application Memory", "Read Available Memory"),
                new Question("Which of these is a relational database?", 1, "MongoDB", "MySQL", "Redis", "Cassandra"),
                new Question("What is the binary form of decimal 10?", 0, "1010", "1100", "1001", "1110"),
                new Question("Which sorting algorithm uses a pivot?", 0, "Quick sort", "Merge sort", "Bubble sort", "Linear search"),
                new Question("What is the main role of an operating system?", 0, "Manage hardware and resources", "Compile programs", "Design web pages", "Store databases"),
                new Question("Which OSI layer handles end-to-end connections?", 2, "Physical", "Network", "Transport", "Application")
        ));
        return all;
    }

    static final class Question {
        final String text;
        final String[] options;
        final int correct;

        Question(String text, int correct, String... options) {
            this.text = text;
            this.correct = correct;
            this.options = options;
        }
    }

    static final class Session {
        final String id = UUID.randomUUID().toString();
        final String category;
        final Map<Integer, Integer> answers = new HashMap<>();
        boolean submitted;

        Session(String category) {
            this.category = category;
        }
    }

    /** Minimal JSON reader and string escaper - no external library needed. */
    static final class Json {
        private final String source;
        private int pos;

        private Json(String source) {
            this.source = source;
        }

        static Object parse(String text) {
            Json reader = new Json(text);
            Object value = reader.readValue();
            reader.skipSpace();
            if (reader.pos != text.length()) throw new IllegalArgumentException("Invalid JSON");
            return value;
        }

        private void skipSpace() {
            while (pos < source.length() && Character.isWhitespace(source.charAt(pos))) pos++;
        }

        private Object readValue() {
            skipSpace();
            char c = source.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> { expect("true"); yield Boolean.TRUE; }
                case 'f' -> { expect("false"); yield Boolean.FALSE; }
                case 'n' -> { expect("null"); yield null; }
                default -> readNumber();
            };
        }

        private void expect(String word) {
            if (!source.startsWith(word, pos)) throw new IllegalArgumentException("Invalid JSON value");
            pos += word.length();
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++;
            skipSpace();
            if (source.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipSpace();
                String key = readString();
                skipSpace();
                if (source.charAt(pos++) != ':') throw new IllegalArgumentException("Expected ':'");
                map.put(key, readValue());
                skipSpace();
                char separator = source.charAt(pos++);
                if (separator == '}') return map;
                if (separator != ',') throw new IllegalArgumentException("Expected ',' or '}'");
            }
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++;
            skipSpace();
            if (source.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                list.add(readValue());
                skipSpace();
                char separator = source.charAt(pos++);
                if (separator == ']') return list;
                if (separator != ',') throw new IllegalArgumentException("Expected ',' or ']'");
            }
        }

        private String readString() {
            if (source.charAt(pos++) != '"') throw new IllegalArgumentException("Expected string");
            StringBuilder result = new StringBuilder();
            while (true) {
                char c = source.charAt(pos++);
                if (c == '"') return result.toString();
                if (c != '\\') { result.append(c); continue; }
                char escape = source.charAt(pos++);
                switch (escape) {
                    case '"', '\\', '/' -> result.append(escape);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u' -> {
                        result.append((char) Integer.parseInt(source.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("Invalid escape");
                }
            }
        }

        private Long readNumber() {
            int start = pos;
            if (source.charAt(pos) == '-') pos++;
            while (pos < source.length() && Character.isDigit(source.charAt(pos))) pos++;
            return Long.parseLong(source.substring(start, pos));
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> asObject(Object value) {
            if (!(value instanceof Map)) throw new IllegalArgumentException("Expected JSON object");
            return (Map<String, Object>) value;
        }

        @SuppressWarnings("unchecked")
        static List<Object> asArray(Object value) {
            if (!(value instanceof List)) throw new IllegalArgumentException("Expected JSON array");
            return (List<Object>) value;
        }

        static String text(Object value) {
            if (value instanceof String) return (String) value;
            throw new IllegalArgumentException("Expected string value");
        }

        static String quote(String value) {
            StringBuilder result = new StringBuilder("\"");
            for (char c : value.toCharArray()) {
                switch (c) {
                    case '"' -> result.append("\\\"");
                    case '\\' -> result.append("\\\\");
                    case '\n' -> result.append("\\n");
                    case '\r' -> result.append("\\r");
                    case '\t' -> result.append("\\t");
                    default -> {
                        if (c < 0x20) result.append(String.format("\\u%04x", (int) c));
                        else result.append(c);
                    }
                }
            }
            return result.append('"').toString();
        }
    }
}
