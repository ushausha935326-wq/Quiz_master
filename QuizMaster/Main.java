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
import java.util.concurrent.TimeUnit;

/**
 * QuizMaster - a quiz server built only with the Java standard library.
 * Question answers and explanations never leave this file before submission.
 */
public class Main {
    // difficulty -> {question count, seconds per question, total seconds}
    static final Map<String, int[]> DIFFICULTY = Map.of(
            "easy", new int[]{10, 30, 300},
            "medium", new int[]{10, 45, 450},
            "hard", new int[]{10, 60, 600}
    );

    static final Path ROOT = staticRoot();
    static final long SESSION_TTL = TimeUnit.HOURS.toMillis(2);
    static final Map<String, Map<String, List<Question>>> BANK = buildBank();
    static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();

    public static void main(String[] args) throws IOException {
        int port = port();
        String host = System.getenv().getOrDefault("HOST", "0.0.0.0");
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/", Main::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("QuizMaster is running at http://localhost:" + port + " (bound to " + host + ")");
    }

    static int port() {
        String value = System.getenv("PORT");
        if (value == null || value.isBlank()) return 8080;
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 && parsed < 65536 ? parsed : 8080;
        } catch (NumberFormatException e) {
            return 8080;
        }
    }

    // Prefer the folder next to the compiled classes, then fall back to the launch folder.
    static Path staticRoot() {
        try {
            Path code = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path folder = Files.isDirectory(code) ? code : code.toString().endsWith(".jar") ? code.getParent() : null;
            if (folder != null && Files.exists(folder.resolve("index.html"))) return folder;
        } catch (Exception ignored) {
            // Fall through to the working directory.
        }
        return Path.of("").toAbsolutePath();
    }

    static void removeOldSessions() {
        long now = System.currentTimeMillis();
        SESSIONS.entrySet().removeIf(entry -> now - entry.getValue().started > SESSION_TTL);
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
        } catch (IllegalArgumentException e) {
            sendIfPossible(exchange, 400, error(e.getMessage()));
        } catch (Exception e) {
            sendIfPossible(exchange, 500, error("Internal server error"));
        }
    }

    static void sendIfPossible(HttpExchange exchange, int status, String json) {
        try {
            if (exchange.getResponseCode() < 0) sendJson(exchange, status, json);
        } catch (IOException ignored) {
            // The response was already started; nothing more can be sent.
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
        String difficulty = Json.text(request.get("difficulty"));
        if (!BANK.containsKey(category)) throw new IllegalArgumentException("Unknown category");
        if (!DIFFICULTY.containsKey(difficulty)) throw new IllegalArgumentException("Unknown difficulty");

        List<Question> questions = BANK.get(category).get(difficulty);
        int[] settings = DIFFICULTY.get(difficulty);
        removeOldSessions();
        Session session = new Session(category, difficulty);
        SESSIONS.put(session.id, session);
        sendJson(exchange, 200, "{\"sessionId\":" + Json.quote(session.id)
                + ",\"questionCount\":" + questions.size()
                + ",\"perQuestion\":" + settings[1]
                + ",\"duration\":" + settings[2] + "}");
    }

    // Only question text and options are sent. Answers and explanations stay on the server.
    static void sendQuestions(HttpExchange exchange) throws IOException {
        Session session = findSession(exchange);
        if (session == null) {
            sendJson(exchange, 404, error("Session not found"));
            return;
        }

        List<Question> questions = BANK.get(session.category).get(session.difficulty);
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

        List<Object> answers = Json.asArray(request.get("answers"));
        int count = BANK.get(session.category).get(session.difficulty).size();
        if (answers.size() != count) throw new IllegalArgumentException("Expected " + count + " answers");
        for (int i = 0; i < count; i++) {
            Object value = answers.get(i);
            if (value == null) continue;
            if (!(value instanceof Long) || (Long) value < 0 || (Long) value > 3) {
                throw new IllegalArgumentException("Invalid answer for question " + (i + 1));
            }
        }

        // Synchronising on the session prevents two simultaneous submits from both winning.
        synchronized (session) {
            if (session.submitted) {
                sendJson(exchange, 409, error("Quiz already submitted"));
                return;
            }
            for (int i = 0; i < count; i++) {
                Object value = answers.get(i);
                if (value != null) session.answers.put(i, ((Long) value).intValue());
            }
            session.submitted = true;
            session.finished = System.currentTimeMillis();
        }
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

        List<Question> questions = BANK.get(session.category).get(session.difficulty);
        int correct = 0, incorrect = 0, unanswered = 0;
        StringBuilder review = new StringBuilder("[");
        for (int i = 0; i < questions.size(); i++) {
            Question question = questions.get(i);
            Integer answer = session.answers.get(i);
            String status;
            int marks;
            if (answer == null) {
                status = "unanswered";
                marks = 0;
                unanswered++;
            } else if (answer == question.correct) {
                status = "correct";
                marks = 1;
                correct++;
            } else {
                status = "incorrect";
                marks = 0;
                incorrect++;
            }
            if (i > 0) review.append(",");
            review.append("{\"index\":").append(i)
                    .append(",\"question\":").append(Json.quote(question.text))
                    .append(",\"selected\":").append(answer == null ? "null" : answer)
                    .append(",\"selectedText\":").append(Json.quote(answer == null ? "Not answered" : question.options[answer]))
                    .append(",\"correct\":").append(question.correct)
                    .append(",\"correctText\":").append(Json.quote(question.options[question.correct]))
                    .append(",\"status\":").append(Json.quote(status))
                    .append(",\"marks\":").append(marks)
                    .append(",\"lost\":").append(marks == 1 ? 0 : 1)
                    .append(",\"explanation\":").append(Json.quote(question.explanation))
                    .append("}");
        }
        review.append("]");

        int total = questions.size();
        int percentage = Math.round(correct * 100f / total);
        long timeTaken = TimeUnit.MILLISECONDS.toSeconds(session.finished - session.started);
        sendJson(exchange, 200, "{\"total\":" + total
                + ",\"correct\":" + correct
                + ",\"incorrect\":" + incorrect
                + ",\"unanswered\":" + unanswered
                + ",\"marks\":" + correct
                + ",\"maxMarks\":" + total
                + ",\"percentage\":" + percentage
                + ",\"timeTaken\":" + timeTaken
                + ",\"message\":" + Json.quote(performanceMessage(percentage))
                + ",\"review\":" + review + "}");
    }

    static String performanceMessage(int percentage) {
        if (percentage >= 90) return "Outstanding. You have mastered this topic.";
        if (percentage >= 70) return "Great work. You know this topic well.";
        if (percentage >= 50) return "Good effort. Review the questions below and try again.";
        return "Keep going. The review below shows exactly where you lost marks.";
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
            case "/images/quizmaster-logo.png" -> "images/quizmaster-logo.png";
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
                : name.endsWith(".png") ? "image/png"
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

    // ---------- Question bank ----------

    static Question q(String text, int correct, String explanation, String... options) {
        return new Question(text, correct, explanation, options);
    }

    static Map<String, List<Question>> levels(List<Question> easy, List<Question> medium, List<Question> hard) {
        Map<String, List<Question>> map = new LinkedHashMap<>();
        map.put("easy", easy);
        map.put("medium", medium);
        map.put("hard", hard);
        return map;
    }

    static Map<String, Map<String, List<Question>>> buildBank() {
        Map<String, Map<String, List<Question>>> all = new LinkedHashMap<>();

        all.put("java", levels(
                List.of(
                        q("Which keyword declares a constant value in Java?", 0, "The final keyword prevents a variable from being reassigned after it is given a value.", "final", "const", "static", "immutable"),
                        q("What is the size of an int in Java?", 1, "Java defines int as a 32-bit signed integer on every platform.", "16 bits", "32 bits", "64 bits", "Platform dependent"),
                        q("Which of these is not a primitive type in Java?", 2, "String is a reference type; boolean, byte and char are primitives.", "boolean", "byte", "String", "char"),
                        q("What does JVM stand for?", 0, "JVM is the Java Virtual Machine that runs compiled bytecode.", "Java Virtual Machine", "Java Variable Manager", "Joint Virtual Module", "Java Verified Methods"),
                        q("Which method is the entry point of a Java application?", 1, "Execution of a Java application begins at the main method.", "start()", "main()", "run()", "init()"),
                        q("What is the default value of a boolean instance variable?", 1, "Instance variables get default values; a boolean defaults to false.", "true", "false", "null", "0"),
                        q("Which collection stores key-value pairs?", 2, "The Map interface stores entries as key-value pairs.", "List", "Set", "Map", "Queue"),
                        q("Which operator performs logical AND in Java?", 0, "The double ampersand is the short-circuit logical AND operator.", "&&", "!", "^", "?:"),
                        q("What happens when an integer is divided by zero in Java?", 1, "Integer division by zero throws an ArithmeticException at runtime.", "Returns infinity", "Throws ArithmeticException", "Returns 0", "Compilation error"),
                        q("Which keyword is used to create a new object?", 1, "The new keyword allocates memory and calls the constructor.", "create", "new", "make", "instance")
                ),
                List.of(
                        q("Which access modifier gives the widest access?", 0, "Public members can be accessed from any class in the program.", "public", "private", "protected", "default"),
                        q("What does the super keyword refer to?", 2, "super is a reference to the immediate superclass of the current object.", "The current object", "A new object", "The immediate superclass", "The interface"),
                        q("Which method compares two strings by their contents?", 2, "equals checks character content, while == compares object references.", "compareTo", "length", "equals", "toString"),
                        q("What is method overloading?", 1, "Overloading means several methods share a name but have different parameter lists.", "Same name, same parameters", "Same name, different parameters", "Same signature in subclasses", "Overriding a constructor"),
                        q("Which of these is a checked exception?", 0, "IOException must be caught or declared; the others are runtime exceptions.", "IOException", "NullPointerException", "RuntimeException", "ArithmeticException"),
                        q("What is the result of 5 / 2 in Java?", 0, "Both operands are integers, so Java performs integer division and truncates the result.", "2", "2.5", "3", "Compilation error"),
                        q("Which collection does not allow duplicate elements?", 1, "A Set models a mathematical set and rejects duplicate values.", "List", "Set", "Map", "Queue"),
                        q("What does a static method belong to?", 0, "A static method belongs to the class rather than to a particular instance.", "The class", "One object", "The package", "The constructor"),
                        q("Which loops check their condition before the body executes?", 3, "Both for and while test the condition first; do-while tests it afterwards.", "Only for", "Only while", "Only do-while", "Both for and while"),
                        q("What is encapsulation?", 1, "Encapsulation bundles data with the methods that operate on it and hides internals.", "Inheriting fields", "Bundling data and methods", "Repeating code", "Sorting objects")
                ),
                List.of(
                        q("What does the transient keyword do?", 2, "Transient fields are skipped when an object is serialised.", "Makes a field final", "Makes a field faster", "Skips the field during serialization", "Locks the field"),
                        q("What structure resolves collisions in a Java HashMap bucket?", 3, "Since Java 8, a bucket becomes a balanced tree once it grows beyond a threshold.", "A queue", "A stack", "A linked list only", "A balanced tree"),
                        q("What does the volatile keyword guarantee?", 1, "Volatile guarantees visibility of updates across threads, not atomic compound operations.", "Atomic increments", "Visibility across threads", "Thread priority", "Synchronous execution"),
                        q("Which design pattern ensures a class has only one instance?", 0, "The Singleton pattern restricts construction to a single object.", "Singleton", "Observer", "Factory", "Adapter"),
                        q("What is the difference between StringBuilder and StringBuffer?", 2, "StringBuffer methods are synchronised, so it is thread-safe but slightly slower.", "StringBuilder is thread-safe", "They are identical", "StringBuffer is thread-safe", "StringBuilder cannot append"),
                        q("Which functional interface supplies a result without input?", 1, "Supplier has no input parameters and returns a value.", "Consumer", "Supplier", "Predicate", "Function"),
                        q("What is the default capacity of an ArrayList?", 0, "An ArrayList starts with a backing array of 10 elements.", "10", "16", "32", "100"),
                        q("Which method makes the current thread wait for another to finish?", 3, "Calling join on a thread blocks until that thread terminates.", "wait()", "sleep()", "notify()", "join()"),
                        q("What is the result of the expression abc == new String(abc)?", 1, "The == operator compares references, and these are two different objects.", "true", "false", "Compilation error", "Depends on the JVM"),
                        q("What does a finally block do?", 2, "The finally block runs whether or not an exception was thrown.", "Runs only on success", "Runs only on failure", "Runs in both cases", "Handles parsing")
                )
        ));

        all.put("gk", levels(
                List.of(
                        q("What is the capital of Japan?", 0, "Tokyo has been the capital of Japan since 1868.", "Tokyo", "Kyoto", "Osaka", "Seoul"),
                        q("Which planet is known as the Red Planet?", 1, "Iron oxide dust gives Mars its reddish appearance.", "Venus", "Mars", "Jupiter", "Mercury"),
                        q("How many continents are there on Earth?", 2, "The seven continents are Africa, Antarctica, Asia, Australia, Europe, North America and South America.", "Five", "Six", "Seven", "Eight"),
                        q("Who wrote the play Hamlet?", 1, "William Shakespeare wrote Hamlet around the year 1600.", "Charles Dickens", "William Shakespeare", "Jane Austen", "Mark Twain"),
                        q("What is the largest ocean on Earth?", 3, "The Pacific Ocean covers more area than all land combined.", "Atlantic Ocean", "Indian Ocean", "Arctic Ocean", "Pacific Ocean"),
                        q("Which gas do plants absorb from the atmosphere?", 1, "Plants take in carbon dioxide for photosynthesis and release oxygen.", "Oxygen", "Carbon dioxide", "Nitrogen", "Hydrogen"),
                        q("In which year did World War II end?", 2, "World War II ended in 1945 after the surrender of Japan.", "1918", "1939", "1945", "1950"),
                        q("What is the chemical symbol for gold?", 1, "Gold is Au, from the Latin word aurum.", "Ag", "Au", "Gd", "Go"),
                        q("Which is the largest mammal on Earth?", 1, "The blue whale can reach lengths of over 30 metres.", "Elephant", "Blue whale", "Giraffe", "Great white shark"),
                        q("How many colours are there in a rainbow?", 2, "A traditional rainbow has seven colours: red through violet.", "Five", "Six", "Seven", "Eight")
                ),
                List.of(
                        q("Which is the longest river in Africa?", 0, "The Nile is the longest river on the African continent.", "Nile", "Congo", "Zambezi", "Niger"),
                        q("Who painted the Mona Lisa?", 3, "Leonardo da Vinci painted the Mona Lisa in the early 1500s.", "Michelangelo", "Raphael", "Donatello", "Leonardo da Vinci"),
                        q("What is the chemical symbol for sodium?", 1, "Sodium is Na, from the Latin word natrium.", "S", "Na", "So", "N"),
                        q("Which country has the largest population in the world today?", 0, "India overtook China as the most populous country in 2023.", "India", "China", "United States", "Indonesia"),
                        q("In which year did the Berlin Wall fall?", 2, "The Berlin Wall fell in November 1989, leading to German reunification.", "1987", "1988", "1989", "1991"),
                        q("Which is the largest hot desert on Earth?", 0, "The Sahara is the largest desert after the polar deserts.", "Sahara", "Arabian", "Gobi", "Kalahari"),
                        q("Who is credited with inventing the telephone?", 1, "Alexander Graham Bell received the first telephone patent in 1876.", "Thomas Edison", "Alexander Graham Bell", "Nikola Tesla", "Guglielmo Marconi"),
                        q("What is the currency of Japan?", 3, "The Japanese yen is one of the most widely traded currencies.", "Yuan", "Won", "Ringgit", "Yen"),
                        q("Which planet has the largest number of known moons?", 2, "Saturn has more confirmed moons than any other planet.", "Jupiter", "Uranus", "Saturn", "Neptune"),
                        q("Which ocean contains the Mariana Trench?", 0, "The Mariana Trench is in the western Pacific Ocean.", "Pacific Ocean", "Atlantic Ocean", "Indian Ocean", "Arctic Ocean")
                ),
                List.of(
                        q("Which treaty formally ended World War I?", 1, "The Treaty of Versailles was signed in 1919.", "Treaty of Paris", "Treaty of Versailles", "Treaty of Tordesillas", "Treaty of Utrecht"),
                        q("What is the study of fossils called?", 2, "Palaeontology examines fossils to understand past life and environments.", "Archaeology", "Geography", "Palaeontology", "Anthropology"),
                        q("Which element has atomic number 79?", 3, "Atomic number 79 is gold, written as Au.", "Silver", "Copper", "Platinum", "Gold"),
                        q("Who wrote On the Origin of Species?", 0, "Charles Darwin published his theory of evolution by natural selection in 1859.", "Charles Darwin", "Isaac Newton", "Albert Einstein", "Louis Pasteur"),
                        q("What is the capital of Australia?", 1, "Canberra was chosen as a compromise between Sydney and Melbourne.", "Sydney", "Canberra", "Melbourne", "Perth"),
                        q("Which organisation was founded in 1945 to promote world peace?", 2, "The United Nations was established in 1945 after World War II.", "European Union", "NATO", "United Nations", "World Bank"),
                        q("What is the hardest naturally occurring substance?", 0, "Diamond scores 10 on the Mohs hardness scale.", "Diamond", "Quartz", "Granite", "Steel"),
                        q("Which planet is known as the morning star?", 1, "Venus is the brightest planet in our sky and appears near sunrise.", "Mercury", "Venus", "Mars", "Jupiter"),
                        q("Who was the first person to walk on the Moon?", 3, "Neil Armstrong stepped onto the Moon in July 1969.", "Yuri Gagarin", "Buzz Aldrin", "Michael Collins", "Neil Armstrong"),
                        q("What is the largest tropical rainforest on Earth?", 2, "The Amazon rainforest spans nine countries in South America.", "Congo rainforest", "Daintree rainforest", "Amazon rainforest", "Sundaland rainforest")
                )
        ));

        all.put("cs", levels(
                List.of(
                        q("What does CPU stand for?", 0, "The CPU, or Central Processing Unit, executes instructions.", "Central Processing Unit", "Computer Personal Unit", "Central Program Utility", "Core Processing Unit"),
                        q("Which data structure follows LIFO order?", 1, "A stack removes the most recently added element first.", "Queue", "Stack", "Tree", "Heap"),
                        q("What is the time complexity of binary search?", 1, "Binary search halves the search range on every step, giving O(log n).", "O(n)", "O(log n)", "O(n squared)", "O(1)"),
                        q("Which protocol delivers web pages to a browser?", 1, "HTTP is the protocol used for transferring web resources.", "FTP", "HTTP", "SMTP", "UDP"),
                        q("What does RAM stand for?", 1, "RAM is Random Access Memory and is volatile.", "Read Access Memory", "Random Access Memory", "Rapid Application Memory", "Read Available Memory"),
                        q("Which of these is a relational database?", 1, "MySQL stores data in tables with defined relationships.", "MongoDB", "MySQL", "Redis", "Cassandra"),
                        q("What is the binary form of decimal 10?", 0, "10 decimal equals 8 plus 2, which is 1010 in binary.", "1010", "1100", "1001", "1110"),
                        q("Which sorting algorithm uses a pivot?", 0, "Quick sort picks a pivot and partitions values around it.", "Quick sort", "Merge sort", "Bubble sort", "Linear search"),
                        q("What is the main role of an operating system?", 0, "An operating system manages hardware and provides services to applications.", "Manage hardware and resources", "Compile programs", "Design web pages", "Store databases"),
                        q("Which OSI layer handles end-to-end connections?", 2, "The Transport layer manages end-to-end communication and reliability.", "Physical", "Network", "Transport", "Application")
                ),
                List.of(
                        q("Which data structure follows FIFO order?", 0, "A queue serves the oldest added element first.", "Queue", "Stack", "Tree", "Graph"),
                        q("What is the time complexity of linear search?", 1, "In the worst case every element is checked once, so it is O(n).", "O(log n)", "O(n)", "O(n log n)", "O(1)"),
                        q("Which OSI layer is responsible for routing?", 1, "The Network layer chooses paths and moves packets between networks.", "Data Link", "Network", "Session", "Presentation"),
                        q("What does DNS do?", 2, "DNS translates human-readable domain names into IP addresses.", "Encrypts files", "Compresses images", "Resolves domain names", "Stores passwords"),
                        q("Which sort has a worst-case time of O(n log n)?", 3, "Merge sort always divides the input in half, so its worst case is O(n log n).", "Quick sort", "Bubble sort", "Insertion sort", "Merge sort"),
                        q("What is the smallest unit of data in computing?", 0, "A bit is a single binary digit, 0 or 1.", "Bit", "Byte", "Word", "Nibble"),
                        q("Which type of memory is volatile?", 1, "RAM loses its contents when power is removed.", "ROM", "RAM", "SSD", "Flash drive"),
                        q("What does a compiler do?", 0, "A compiler translates source code into another language, usually machine code.", "Translates source code", "Manages memory", "Sends packets", "Renders images"),
                        q("Which transport protocol is connectionless?", 3, "UDP sends datagrams without establishing a connection.", "TCP", "HTTP", "FTP", "UDP"),
                        q("What does API stand for?", 2, "API means Application Programming Interface.", "Automated Program Interface", "Applied Protocol Integration", "Application Programming Interface", "Advanced Program Interaction")
                ),
                List.of(
                        q("What is the amortised cost of appending to a dynamic array?", 1, "Occasional resizing is rare enough that append averages O(1).", "O(log n)", "O(1)", "O(n)", "O(n log n)"),
                        q("Which algorithm handles shortest paths with negative edge weights?", 3, "Bellman-Ford relaxes all edges repeatedly and supports negative weights.", "Dijkstra", "BFS", "A star", "Bellman-Ford"),
                        q("What is a deadlock?", 2, "A deadlock occurs when processes wait forever for resources held by each other.", "A fast context switch", "A memory leak", "A circular resource wait", "A cache miss"),
                        q("Which structure supports efficient range queries?", 0, "A segment tree stores interval aggregates for fast range queries.", "Segment tree", "Linked list", "Queue", "Hash set"),
                        q("What does virtual memory provide?", 1, "Virtual memory uses disk storage to extend the apparent size of RAM.", "Faster CPU", "An extension of RAM", "More cores", "A larger screen"),
                        q("Which sorting algorithm is stable by default?", 3, "Merge sort preserves the relative order of equal elements.", "Quick sort", "Heap sort", "Selection sort", "Merge sort"),
                        q("How do threads differ from processes?", 2, "Threads of one process share its memory address space.", "Threads have separate memory", "Threads cannot run in parallel", "Threads share the process memory", "Processes share registers"),
                        q("Which TCP/IP layer matches the OSI application, session and presentation layers?", 0, "The TCP/IP application layer covers the top three OSI layers.", "Application", "Transport", "Internet", "Link"),
                        q("What is the time complexity of building a binary heap from n items?", 1, "Bottom-up heap construction runs in linear time, O(n).", "O(n log n)", "O(n)", "O(log n)", "O(n squared)"),
                        q("What is a race condition?", 3, "A race condition occurs when concurrent operations on shared data produce unpredictable results.", "A CPU overheat", "A network timeout", "A compiler warning", "Concurrent shared-data access")
                )
        ));

        all.put("python", levels(
                List.of(
                        q("Which keyword defines a function in Python?", 0, "The def keyword starts a function definition.", "def", "function", "fun", "define"),
                        q("What is the type of the value 3.14?", 2, "Numbers with a decimal point are floats in Python.", "int", "str", "float", "bool"),
                        q("Which symbol starts a comment in Python?", 1, "Everything after a hash sign on a line is a comment.", "//", "#", "/*", "--"),
                        q("Which function returns the length of a list?", 0, "The built-in len function returns the number of items.", "len", "size", "length", "count"),
                        q("Which loop is best for iterating over a sequence?", 1, "A for loop walks directly over items of a sequence.", "while", "for", "do", "repeat"),
                        q("What does the print function do?", 3, "print writes text to standard output.", "Reads input", "Deletes a file", "Sorts a list", "Writes to the console"),
                        q("Which collection is ordered and mutable?", 0, "A list keeps insertion order and can be changed.", "list", "tuple", "set", "frozenset"),
                        q("What is the value of 2 raised to the power 3?", 2, "The double asterisk is exponentiation, so 2 to the power 3 is 8.", "6", "9", "8", "16"),
                        q("Which operator checks equality of values?", 0, "The double equals sign compares values in Python.", "==", "=", "===", "is"),
                        q("Which statement handles runtime errors?", 3, "A try block paired with except handles exceptions.", "if else", "for else", "switch", "try except")
                ),
                List.of(
                        q("What is a list comprehension?", 1, "It is a compact way to build a list from an iterable.", "A loop keyword", "A concise way to create a list", "A sorting method", "A class decorator"),
                        q("Which keyword defines a class?", 0, "The class keyword introduces a class definition.", "class", "struct", "object", "type"),
                        q("What does the parameter self refer to?", 2, "self refers to the instance on which a method was called.", "The module", "The class itself", "The current instance", "The parent class"),
                        q("Which function reads a line from the user?", 1, "input reads a line and returns it as a string.", "read", "input", "scan", "gets"),
                        q("What is the difference between == and is?", 3, "== compares values, while is compares object identity.", "They are identical", "is compares values", "== compares types", "is compares identity"),
                        q("Which module provides regular expressions?", 0, "The re module contains regular expression tools.", "re", "regex", "string", "pattern"),
                        q("What does a lambda expression create?", 2, "A lambda defines a small anonymous function.", "A class", "A module", "An anonymous function", "A list"),
                        q("Which list method adds one item to the end?", 1, "append adds a single element to the end of a list.", "add", "append", "insert", "push"),
                        q("What does a dictionary store?", 3, "A dictionary maps keys to values.", "Only numbers", "Ordered records only", "Only strings", "Key-value pairs"),
                        q("Which statement exits a loop immediately?", 0, "break stops the nearest enclosing loop.", "break", "continue", "pass", "return")
                ),
                List.of(
                        q("What is the average time to check membership in a set?", 1, "Sets use hashing, so membership checks are O(1) on average.", "O(n)", "O(1)", "O(log n)", "O(n log n)"),
                        q("What does a leading underscore on a name usually mean?", 2, "It signals that the name is intended to be private by convention.", "It is a comment", "It is a keyword", "It is intended to be private", "It is a constant"),
                        q("Which decorator turns a method into a class method?", 0, "classmethod passes the class as the first argument.", "classmethod", "staticmethod", "property", "abstractmethod"),
                        q("What does a generator do?", 3, "A generator yields values lazily and keeps its state between calls.", "Returns a list at once", "Creates a class", "Runs in parallel", "Yields values lazily"),
                        q("What does the with statement guarantee?", 1, "It uses a context manager to clean up resources reliably.", "Faster loops", "Proper resource cleanup", "Automatic sorting", "Thread safety"),
                        q("Which collection is efficient as a queue?", 2, "collections.deque supports fast appends and pops at both ends.", "list", "tuple", "deque", "set"),
                        q("What is the Global Interpreter Lock?", 0, "The GIL allows only one thread to execute Python bytecode at a time in CPython.", "A thread limit", "Only one thread executes bytecode", "A memory lock", "A import guard"),
                        q("What does map return in Python 3?", 3, "map returns an iterator that produces transformed values.", "A list", "A tuple", "A dictionary", "An iterator"),
                        q("Which method is called when an instance is created?", 1, "The __init__ method initialises a newly created object.", "new", "__init__", "create", "__call__"),
                        q("What is a metaclass?", 2, "A metaclass is a class whose instances are themselves classes.", "A parent class", "A design pattern", "A class that creates classes", "A type alias")
                )
        ));

        all.put("web", levels(
                List.of(
                        q("What does HTTP stand for?", 2, "HTTP is the HyperText Transfer Protocol used by the web.", "High Transfer Text Protocol", "Hyperlink Text Protocol", "HyperText Transfer Protocol", "Hyper Transfer Text Protocol"),
                        q("Which language styles web pages?", 1, "CSS controls presentation, while HTML controls structure.", "HTML", "CSS", "SQL", "Java"),
                        q("What is the root element of an HTML document?", 0, "All other elements are descendants of the html element.", "html", "body", "head", "document"),
                        q("Which tag creates a hyperlink?", 3, "The anchor tag with an href attribute creates a link.", "link", "href", "url", "a"),
                        q("What does URL stand for?", 1, "A URL is a Uniform Resource Locator.", "Uniform Resource Link", "Uniform Resource Locator", "Universal Resource Label", "Unified Resource Location"),
                        q("Which protocol secures web traffic?", 2, "HTTPS is HTTP over TLS.", "FTP", "SMTP", "HTTPS", "Telnet"),
                        q("What is a web server?", 0, "A web server stores and delivers web resources to clients.", "Software that serves web pages", "A browser plugin", "A database table", "An HTML tag"),
                        q("Which tag defines a paragraph?", 1, "The p element represents a paragraph.", "span", "p", "div", "br"),
                        q("What does DOM stand for?", 3, "The DOM is the Document Object Model representation of a page.", "Data Object Model", "Document Object Module", "Display Object Model", "Document Object Model"),
                        q("Which language runs inside a browser?", 0, "JavaScript is the standard scripting language of the web browser.", "JavaScript", "Python", "C", "Rust")
                ),
                List.of(
                        q("What is responsive web design?", 1, "Responsive design adapts layout to different screen sizes.", "One fixed layout", "Layouts that adapt to the screen", "Only mobile pages", "Only desktop pages"),
                        q("Which HTTP method usually submits form data?", 0, "POST sends data in the request body.", "POST", "GET", "HEAD", "OPTIONS"),
                        q("What is a cookie?", 2, "A cookie is a small piece of data stored by the browser.", "A script file", "A server process", "A small client-side data store", "An image format"),
                        q("Which CSS mechanism handles one-dimensional layouts?", 3, "Flexbox lays out items along a single axis.", "Grid", "Float", "Position", "Flexbox"),
                        q("What does REST stand for?", 0, "REST means Representational State Transfer.", "Representational State Transfer", "Remote State Transfer", "Representational Service Transport", "Resource State Transfer"),
                        q("Which status code means Not Found?", 1, "HTTP 404 indicates the requested resource does not exist.", "403", "404", "500", "301"),
                        q("What is a CDN?", 2, "A Content Delivery Network serves assets from locations near users.", "A code editor", "A database index", "Content Delivery Network", "A browser cache"),
                        q("Which attribute makes a text input mandatory?", 0, "The required attribute triggers built-in validation.", "required", "mandatory", "needed", "validate"),
                        q("What does AJAX allow?", 3, "AJAX lets a page exchange data with a server without a full reload.", "Only image loading", "Only CSS animations", "Server-side rendering", "Asynchronous data exchange"),
                        q("Which tag embeds JavaScript in a page?", 1, "The script tag contains or references JavaScript code.", "style", "script", "js", "code")
                ),
                List.of(
                        q("What is the main job of a service worker?", 1, "Service workers enable caching, offline use and background tasks.", "Style components", "Cache assets and handle offline use", "Run SQL queries", "Compile JavaScript"),
                        q("What does CORS allow?", 2, "CORS lets a server permit requests from other origins in a controlled way.", "Faster images", "Local storage only", "Controlled cross-origin requests", "HTTPS encryption"),
                        q("Which status code indicates rate limiting?", 3, "HTTP 429 means Too Many Requests.", "401", "403", "408", "429"),
                        q("What is the key difference between let and var?", 0, "let is block scoped, while var is function scoped.", "let is block scoped", "var is block scoped", "let cannot be reassigned", "var is not hoisted"),
                        q("What is a progressive web app?", 1, "A PWA is a web app with native-like features such as offline support.", "A Python package", "A web app with native-like features", "A CSS framework", "A server operating system"),
                        q("Which CSS module handles two-dimensional layouts?", 3, "CSS Grid lays out items in rows and columns.", "Flexbox", "Float", "Position", "CSS Grid"),
                        q("What is lazy loading?", 0, "Lazy loading defers resource loading until the resource is needed.", "Deferring resource load", "Compressing images", "Caching CSS", "Minifying scripts"),
                        q("What does a Content-Security-Policy header do?", 2, "It restricts which sources of content a browser may load.", "Speeds up DNS", "Encrypts cookies", "Restricts resource sources", "Blocks all scripts"),
                        q("What is the main improvement of HTTP/2 over HTTP/1.1?", 1, "Multiplexing sends multiple requests over one connection.", "Larger headers", "Multiplexing", "Text-only protocol", "Fewer status codes"),
                        q("What is a WebSocket?", 3, "A WebSocket provides a full-duplex communication channel over TCP.", "A CSS unit", "A JavaScript library", "A security header", "A full-duplex TCP channel")
                )
        ));

        all.put("htmlcss", levels(
                List.of(
                        q("What does HTML stand for?", 0, "HTML is the HyperText Markup Language used to structure pages.", "HyperText Markup Language", "High Text Markup Language", "Hyperlink Text Markup", "HyperText Marking Language"),
                        q("Which tag sets the page title shown in the browser tab?", 1, "The title element inside head sets the tab title.", "head", "title", "meta", "header"),
                        q("What does CSS stand for?", 2, "CSS means Cascading Style Sheets.", "Computer Style Sheets", "Creative Style Sheets", "Cascading Style Sheets", "Colour Style Sheets"),
                        q("Which attribute specifies an image file?", 0, "The src attribute gives the image source URL.", "src", "alt", "href", "data"),
                        q("Which tag inserts a line break?", 3, "The br element produces a single line break.", "hr", "p", "span", "br"),
                        q("What is the default display value of a div?", 0, "A div is a block-level element by default.", "block", "inline", "flex", "none"),
                        q("Which CSS property changes text colour?", 1, "The color property sets the foreground text colour.", "background", "color", "font", "border"),
                        q("Which tag creates a numbered list?", 2, "The ol element defines an ordered list.", "ul", "li", "ol", "dl"),
                        q("What does the margin property control?", 3, "Margin is the space outside an element border.", "Inner spacing", "Border width", "Text size", "Space outside the element"),
                        q("Which selector targets an element with id main?", 1, "An id selector uses a hash sign.", ".main", "#main", "main", "id=main")
                ),
                List.of(
                        q("Which declaration enables a flex container?", 0, "Setting display to flex creates a flex formatting context.", "display: flex", "position: flex", "float: flex", "align: flex"),
                        q("What is the difference between id and class?", 2, "An id should be unique on a page, while a class can be reused.", "They are identical", "id can be reused", "id is unique, class is reusable", "class is unique"),
                        q("Which meta tag controls the mobile viewport?", 1, "The viewport meta tag tells browsers how to scale the page.", "charset", "viewport", "description", "author"),
                        q("What does box-sizing border-box include?", 0, "With border-box, padding and border are included in the set width and height.", "Padding and border", "Only content", "Only margin", "Only border"),
                        q("Which pseudo-class styles a hovered link?", 3, "The hover pseudo-class applies while the pointer is over the element.", "visited", "active", "focus", "hover"),
                        q("Which tag represents a self-contained article?", 2, "The article element represents independent content.", "section", "aside", "article", "div"),
                        q("Which CSS unit is relative to the root font size?", 1, "One rem equals the root element font size.", "em", "rem", "px", "vh"),
                        q("What does position sticky do?", 0, "A sticky element behaves like relative until it reaches a scroll threshold.", "Sticks during scrolling", "Fixes to the viewport always", "Removes the element", "Centres the element"),
                        q("Which attribute gives an image alternative text?", 2, "The alt attribute describes an image for accessibility.", "title", "src", "alt", "name"),
                        q("What is a media query used for?", 3, "Media queries apply styles based on device or viewport conditions.", "Adding animations", "Loading scripts", "Creating variables", "Applying conditional styles")
                ),
                List.of(
                        q("What are CSS custom properties used for?", 1, "Custom properties store reusable values, often written with two leading dashes.", "Animations", "Reusable variable values", "Layout grids only", "Font loading"),
                        q("What does z-index control?", 2, "z-index controls stacking order of positioned elements.", "Font weight", "Line height", "Stacking order", "Opacity"),
                        q("Which selector matches elements with a given attribute?", 0, "An attribute selector is written with square brackets.", "[attribute]", ".attribute", "#attribute", "attribute"),
                        q("How does visibility hidden differ from display none?", 3, "visibility hidden keeps the space, while display none removes it from layout.", "They are the same", "display none keeps space", "visibility hidden removes space", "visibility hidden keeps space"),
                        q("Which CSS function draws a smooth colour transition?", 1, "linear-gradient creates a linear gradient image.", "linear-fade", "linear-gradient", "color-blend", "gradient-line"),
                        q("What does the aspect-ratio property do?", 2, "It sets a preferred width-to-height ratio for an element.", "Sets font ratio", "Sets opacity", "Maintains width-to-height ratio", "Sets zoom"),
                        q("Which browser API offers large-scale client storage?", 0, "IndexedDB stores significant structured data in the browser.", "IndexedDB", "Title attribute", "CSS variables", "History API"),
                        q("What does transform rotate do?", 3, "It rotates an element around its transform origin.", "Changes opacity", "Changes colour", "Scales an element", "Rotates an element"),
                        q("How do you group several selectors with one rule?", 1, "Separate the selectors with commas.", "With a plus sign", "With commas", "With a colon", "With a semicolon"),
                        q("What does BEM stand for in CSS naming?", 2, "BEM means Block, Element, Modifier.", "Basic Element Model", "Block Element Method", "Block Element Modifier", "Box Element Model")
                )
        ));

        all.put("javascript", levels(
                List.of(
                        q("Which keyword declares a block-scoped variable?", 0, "let declares a variable scoped to the nearest block.", "let", "var only", "scope", "block"),
                        q("Which built-in object represents the browser window?", 1, "In a browser, window is the global object for the current browsing context.", "document", "window", "global", "screen"),
                        q("Which operator checks value and type?", 2, "The triple equals operator performs a strict comparison.", "==", "=", "===", "<=>"),
                        q("What is the type of the value 42?", 0, "Numbers in JavaScript, including integers, have type number.", "number", "integer", "string", "undefined"),
                        q("Which array method adds an item to the end?", 3, "push appends one or more elements to an array.", "pop", "shift", "unshift", "push"),
                        q("What does JSON stand for?", 1, "JSON means JavaScript Object Notation.", "Java Serialized Object Notation", "JavaScript Object Notation", "JavaScript Object Network", "JSON Object Notation"),
                        q("Which event fires when a button is clicked?", 2, "The click event is dispatched for a mouse or keyboard activation.", "change", "input", "click", "submit"),
                        q("Which keyword defines a function?", 0, "The function keyword starts a function declaration.", "function", "def", "func", "method"),
                        q("Which array method transforms each element into a new array?", 1, "map returns a new array built from applying a callback to each element.", "forEach", "map", "reduce", "find"),
                        q("What does the value null represent?", 3, "null represents the deliberate absence of any object value.", "Zero", "An empty string", "Undefined variable", "No object value")
                ),
                List.of(
                        q("What is the main difference between let and var?", 0, "let is block scoped, while var is function scoped.", "let is block scoped", "var is block scoped", "let cannot be reassigned", "var is not hoisted"),
                        q("What does the spread operator do?", 2, "Three dots expand an iterable into individual elements.", "Deletes properties", "Sorts values", "Expands an iterable", "Creates a class"),
                        q("What is a Promise?", 1, "A Promise represents a value that may be available later.", "A loop control", "A future result object", "A DOM node", "A CSS rule"),
                        q("Which array method selects matching elements?", 3, "filter returns a new array containing elements that pass a test.", "map", "forEach", "reduce", "filter"),
                        q("In a method, what does this refer to?", 0, "this refers to the object on which the method was called.", "The calling object", "The global object always", "The function itself", "The window only"),
                        q("What is event bubbling?", 2, "An event triggered on a child propagates up through its ancestors.", "Events stop immediately", "Events run in reverse only", "Events propagate upward", "Events are duplicated"),
                        q("Which operator is the nullish coalescing operator?", 1, "Double question marks return the right value only for null or undefined.", "||", "??", "&&", "?."),
                        q("What is the result of typeof null?", 0, "For historical reasons, typeof null returns object.", "object", "null", "undefined", "number"),
                        q("What does the async keyword do for a function?", 3, "An async function always returns a Promise.", "Makes it synchronous", "Removes errors", "Runs it in a thread", "Returns a Promise"),
                        q("Which storage survives a browser restart?", 1, "localStorage keeps data until it is explicitly removed.", "sessionStorage", "localStorage", "Memory cache", "Cookie session")
                ),
                List.of(
                        q("What is the JavaScript event loop?", 2, "The event loop moves queued callbacks onto the call stack when it is clear.", "A sorting routine", "A memory allocator", "A callback scheduling mechanism", "A CSS animation"),
                        q("What is hoisting?", 0, "Declarations are conceptually moved to the top of their scope before execution.", "Declarations are moved to scope top", "Functions are deleted", "Variables are encrypted", "Code is reordered randomly"),
                        q("What is a closure?", 3, "A closure is a function that remembers variables from its lexical scope.", "A closed loop", "A private class", "An ended promise", "A function with remembered scope"),
                        q("What does Object.freeze do?", 1, "Object.freeze prevents existing properties from being changed.", "Deletes the object", "Prevents modifications", "Copies to a new object", "Makes it asynchronous"),
                        q("What is the prototype chain?", 2, "Objects inherit properties through a chain of prototype objects.", "A loop of constructors", "A CSS cascade", "Inherited property lookup", "A callback queue"),
                        q("Which API fetches resources asynchronously?", 0, "The fetch API returns a Promise for a network response.", "fetch", "alert", "document.write", "eval only"),
                        q("What is a generator function?", 3, "A generator can pause with yield and resume later.", "A function with no name", "A class constructor", "A promise chain", "A pausing function"),
                        q("What does reduce do on an array?", 1, "reduce accumulates all elements into a single result.", "Sorts elements", "Accumulates a result", "Counts elements only", "Removes duplicates"),
                        q("What is the difference between == and ===?", 2, "Double equals coerces types, triple equals does not.", "No difference", "=== is slower only", "=== checks type as well", "== checks type only"),
                        q("What is a microtask?", 0, "Microtasks run after the current stack and before the next macrotask.", "A small DOM node", "A fast animation", "A queued thread", "A deleted callback")
                )
        ));

        all.put("dbms", levels(
                List.of(
                        q("What does DBMS stand for?", 0, "DBMS means Database Management System.", "Database Management System", "Data Binary Management System", "Database Managed Storage", "Data Management Software"),
                        q("Which language queries relational databases?", 1, "SQL is the standard language for relational databases.", "HTML", "SQL", "CSS", "C"),
                        q("What is a table in a relational database?", 2, "A table is a collection of rows and columns.", "A query result", "A file", "Rows and columns", "A script"),
                        q("Which key uniquely identifies each row?", 0, "A primary key uniquely identifies a record.", "Primary key", "Foreign key", "Alternate key", "Candidate key"),
                        q("Which SQL command retrieves data?", 3, "SELECT retrieves rows from one or more tables.", "INSERT", "UPDATE", "DELETE", "SELECT"),
                        q("What is a database schema?", 1, "A schema describes the structure of the database.", "A query", "The structure definition", "A backup", "A user account"),
                        q("Which command adds a new row?", 0, "INSERT adds rows to a table.", "INSERT", "SELECT", "ALTER", "DROP"),
                        q("What is a foreign key?", 2, "A foreign key references a primary key in another table.", "A duplicate key", "An encrypted key", "A reference to another table key", "A temporary key"),
                        q("Which database model uses tables?", 3, "The relational model organises data into tables.", "Hierarchical", "Network", "Object", "Relational"),
                        q("What does ACID stand for?", 1, "ACID means Atomicity, Consistency, Isolation and Durability.", "Atomic, Consistent, Independent, Durable", "Atomicity, Consistency, Isolation, Durability", "Automatic, Consistent, Isolated, Data", "Atomicity, Concurrency, Integrity, Durability")
                ),
                List.of(
                        q("Which SQL clause filters rows?", 0, "The WHERE clause filters rows before grouping or ordering.", "WHERE", "GROUP BY", "ORDER BY", "HAVING"),
                        q("What is normalisation?", 1, "Normalisation organises data to reduce redundancy and anomalies.", "Adding indexes", "Reducing redundancy", "Backing up data", "Encrypting data"),
                        q("Which command changes existing rows?", 2, "UPDATE modifies rows that match a condition.", "INSERT", "SELECT", "UPDATE", "CREATE"),
                        q("What does a join do?", 3, "A join combines rows from related tables.", "Deletes rows", "Sorts rows", "Creates a table", "Combines rows from tables"),
                        q("Which SQL function counts rows?", 0, "COUNT returns the number of matching rows.", "COUNT", "SUM", "AVG", "MAX"),
                        q("What is an index?", 1, "An index is a structure that speeds up data retrieval.", "A backup file", "A lookup structure", "A user permission", "A view"),
                        q("Which command removes a table?", 3, "DROP TABLE deletes the table definition and data.", "DELETE TABLE", "REMOVE TABLE", "TRUNCATE TABLE", "DROP TABLE"),
                        q("What is a view?", 0, "A view is a virtual table based on a stored query.", "A virtual table", "A physical copy", "A trigger", "An index"),
                        q("Which constraint prevents duplicate values?", 2, "The UNIQUE constraint enforces distinct values.", "NOT NULL", "CHECK", "UNIQUE", "DEFAULT"),
                        q("What is a transaction?", 1, "A transaction is a group of operations treated as one unit of work.", "A single query", "A unit of work", "A table copy", "A user session")
                ),
                List.of(
                        q("Which normal form removes transitive dependencies?", 2, "Third Normal Form removes columns not dependent on the key.", "1NF", "2NF", "3NF", "BCNF"),
                        q("What is a deadlock in a database?", 0, "A deadlock happens when transactions wait for locks held by each other.", "A circular lock wait", "A slow query", "A missing index", "A disk failure"),
                        q("Which clause groups rows before aggregation?", 3, "GROUP BY groups rows so aggregate functions can be applied.", "WHERE", "ORDER BY", "HAVING", "GROUP BY"),
                        q("What is a key difference between DELETE and TRUNCATE?", 1, "TRUNCATE is a DDL operation and is usually not row-by-row logged.", "DELETE is faster", "TRUNCATE is DDL", "They are identical", "DELETE removes the table"),
                        q("Which isolation level prevents phantom reads?", 0, "Serializable isolation prevents phantoms by isolating transactions fully.", "Serializable", "Read Committed", "Read Uncommitted", "Repeatable Read"),
                        q("What is a composite key?", 2, "A composite key uses more than one column to identify a row.", "A single primary key", "A foreign key pair", "A key made of multiple columns", "An index"),
                        q("Which join returns every row from the left table?", 0, "A LEFT JOIN keeps all left rows, filling missing matches with nulls.", "LEFT JOIN", "RIGHT JOIN", "INNER JOIN", "CROSS JOIN"),
                        q("What is a stored procedure?", 3, "A stored procedure is a saved, precompiled program of SQL statements.", "A backup", "An index", "A view", "A saved SQL program"),
                        q("Which database model stores documents?", 1, "Document databases store data as documents such as JSON.", "Relational", "Document", "Hierarchical", "Graph"),
                        q("What does a trigger do?", 2, "A trigger runs automatically when a table event occurs.", "Creates indexes", "Encrypts data", "Runs on table events", "Backs up tables")
                )
        ));

        all.put("dsa", levels(
                List.of(
                        q("What does LIFO stand for?", 0, "Last In First Out describes a stack.", "Last In First Out", "Least In First Out", "Linear In First Out", "Latest In First Out"),
                        q("Which structure keeps track of recursive function calls?", 1, "Each recursive call is pushed onto the call stack and popped when it returns.", "Queue", "Call stack", "Heap", "Hash table"),
                        q("What is the cost of accessing an array element by index?", 2, "Arrays support direct indexing in constant time, O(1).", "O(n)", "O(log n)", "O(1)", "O(n log n)"),
                        q("Which structure stores key-value pairs?", 3, "A hash map associates keys with values.", "List", "Stack", "Tree", "Hash map"),
                        q("What is a tree?", 0, "A tree is a hierarchy of nodes with a root and children.", "A hierarchical node structure", "A linear list", "A sorted array", "A network graph only"),
                        q("Which algorithm searches a sorted array efficiently?", 1, "Binary search repeatedly halves the search interval.", "Linear search", "Binary search", "Bubble sort", "DFS"),
                        q("What is the top node of a tree called?", 2, "The root is the node with no parent.", "Leaf", "Branch", "Root", "Parent"),
                        q("Which sort repeatedly swaps adjacent out-of-order items?", 0, "Bubble sort compares and swaps neighbours until no swaps remain.", "Bubble sort", "Merge sort", "Quick sort", "Heap sort"),
                        q("What is the operation that adds an item to a stack?", 3, "Push adds an item to the top of a stack.", "enqueue", "add", "insert", "push"),
                        q("Which structure uses nodes linked by next pointers?", 1, "A linked list stores each node with a pointer to the next node.", "Array", "Linked list", "Hash set", "Heap")
                ),
                List.of(
                        q("What is the average time to look up a key in a hash map?", 2, "With a good hash function, lookup is O(1) on average.", "O(n)", "O(log n)", "O(1)", "O(n log n)"),
                        q("Which traversal visits the root before its children?", 0, "Preorder visits root, left subtree, then right subtree.", "Preorder", "Inorder", "Postorder", "Level order"),
                        q("What makes a binary tree balanced?", 2, "The height difference between subtrees stays small, keeping operations fast.", "It has only leaves", "It is always full", "Subtree heights stay close", "It has no root"),
                        q("Which structure is used for breadth-first search?", 3, "BFS uses a queue to visit nodes level by level.", "Stack", "Heap", "Priority queue", "Queue"),
                        q("What is the worst-case time of quick sort?", 0, "Poor pivot choices can produce O(n squared) behaviour.", "O(n squared)", "O(n log n)", "O(log n)", "O(n)"),
                        q("Which sort is stable and guaranteed O(n log n)?", 1, "Merge sort preserves equal-element order and always divides input in half.", "Quick sort", "Merge sort", "Heap sort", "Selection sort"),
                        q("What is a heap?", 2, "A heap is a complete binary tree satisfying a heap-order property.", "A sorted list", "A balanced BST only", "A complete binary tree", "A graph"),
                        q("What is memoisation?", 0, "Memoisation caches results of expensive subproblems.", "Caching subproblem results", "Sorting an array", "Deleting duplicates", "Balancing a tree"),
                        q("What is the cost of inserting at the head of a linked list?", 3, "If the head pointer is known, insertion at the head is O(1).", "O(n)", "O(log n)", "O(n log n)", "O(1)"),
                        q("Which structure supports efficient priority retrieval?", 1, "A heap or priority queue returns the highest-priority item quickly.", "Hash map", "Heap", "Linked list", "Array")
                ),
                List.of(
                        q("What is amortised analysis used for?", 1, "It averages the cost of an operation over a sequence of operations.", "Worst-case only", "Average over a sequence", "Best case only", "Memory sizing"),
                        q("Which method detects a cycle in a directed graph?", 0, "Depth-first search can detect back edges that indicate cycles.", "DFS with visited states", "Binary search", "Merge sort", "Heap build"),
                        q("What problem does Dijkstra's algorithm solve?", 2, "It finds shortest paths when all edge weights are non-negative.", "Maximum flow", "Minimum spanning tree", "Shortest paths", "Topological order"),
                        q("What does a disjoint-set structure support?", 3, "Union-find supports merging sets and checking connectivity.", "Sorting", "Hashing strings", "Range queries", "Union and find operations"),
                        q("What is the cost of inserting sorted values into a plain BST?", 0, "A skewed tree of height n makes insertion O(n squared) overall.", "O(n squared)", "O(n log n)", "O(log n)", "O(1)"),
                        q("Which tree balances itself using node colours?", 1, "A red-black tree enforces balance with colour rules.", "AVL tree", "Red-black tree", "B-tree", "Trie"),
                        q("What is a segment tree designed for?", 2, "It answers range queries and updates in logarithmic time.", "String matching", "Graph colouring", "Range queries", "Hash indexing"),
                        q("Which algorithm finds a minimum spanning tree?", 0, "Kruskal's algorithm greedily adds the cheapest safe edges.", "Kruskal's", "Dijkstra's", "Quick sort", "BFS"),
                        q("What is a topological sort?", 3, "It orders vertices so dependencies come before dependents.", "A sorting network", "A tree traversal", "A hashing method", "An ordering of a DAG"),
                        q("Which structure is typical for an LRU cache?", 1, "A hash map plus a doubly linked list gives O(1) get and put.", "Array plus stack", "Hash map plus doubly linked list", "Binary tree", "Heap alone")
                )
        ));

        all.put("ai", levels(
                List.of(
                        q("What does AI stand for?", 0, "AI means Artificial Intelligence.", "Artificial Intelligence", "Automated Instruction", "Applied Intelligence", "Artificial Interface"),
                        q("Which language is widely used for AI development?", 1, "Python has rich libraries and simple syntax for AI work.", "C", "Python", "COBOL", "Assembly"),
                        q("What is machine learning?", 2, "Machine learning builds systems that improve from data.", "Hard-coded rules only", "Database indexing", "Learning patterns from data", "Image compression"),
                        q("Which library is common for numerical computing in Python?", 3, "NumPy provides fast arrays and numerical tools.", "Pandas", "Django", "Flask", "NumPy"),
                        q("What is a neural network?", 0, "A neural network is layers of connected nodes that learn weights.", "Layers of connected nodes", "A database table", "A sorting algorithm", "A web protocol"),
                        q("Which learning type uses labelled examples?", 1, "Supervised learning learns from input-output pairs.", "Unsupervised", "Supervised", "Reinforcement", "Self-supervised"),
                        q("What is a chatbot?", 2, "A chatbot is a program that converses with users.", "A security tool", "A database index", "A conversational program", "A compiler"),
                        q("Which field enables machines to interpret images?", 3, "Computer vision focuses on visual understanding.", "Natural language processing", "Robotics", "Speech recognition", "Computer vision"),
                        q("What is training data?", 0, "Training data is the examples used to fit a model.", "Examples used to fit a model", "A test report", "A model deployment", "A user interface"),
                        q("Which library is popular for deep learning?", 1, "PyTorch is widely used for building neural networks.", "Requests", "PyTorch", "NumPy only", "BeautifulSoup")
                ),
                List.of(
                        q("What is overfitting?", 2, "An overfit model memorises training data and performs badly on new data.", "Under-training", "Too little data only", "Good training, poor generalisation", "A fast model"),
                        q("Which algorithm is commonly used for classification?", 0, "A decision tree splits features to classify examples.", "Decision tree", "Linear regression", "K-means", "PageRank"),
                        q("What is the purpose of a loss function?", 1, "A loss function measures how wrong a prediction is.", "Speeds up training", "Measures prediction error", "Stores data", "Draws charts"),
                        q("What is unsupervised learning?", 3, "Unsupervised learning finds structure in unlabelled data.", "Learning with labels", "Learning with rewards", "Rule-based learning", "Learning without labels"),
                        q("Which activation function outputs values between 0 and 1?", 2, "The sigmoid function maps any input into the range 0 to 1.", "ReLU", "Tanh", "Sigmoid", "Softmax"),
                        q("What does backpropagation do?", 0, "Backpropagation computes gradients for updating network weights.", "Computes gradients", "Compresses images", "Sorts data", "Validates input"),
                        q("Which technique checks performance on unseen data?", 1, "A train-test split holds out part of the data for evaluation.", "Data duplication", "Train-test split", "Feature deletion", "Hard coding"),
                        q("What is a convolutional neural network mainly used for?", 3, "CNNs are effective on image and spatial data.", "Text sorting", "Database queries", "Speech synthesis", "Image recognition"),
                        q("Which architecture dominates modern language models?", 2, "Transformers use attention to process sequences efficiently.", "Perceptron", "Autoencoder", "Transformer", "Self-organising map"),
                        q("What is regularisation?", 0, "Regularisation discourages overly complex models to reduce overfitting.", "Discouraging complexity", "Adding more layers", "Removing all features", "Increasing epochs")
                ),
                List.of(
                        q("What is the vanishing gradient problem?", 1, "Gradients become too small for early layers to learn effectively.", "Gradients explode", "Gradients shrink too much", "Data is too large", "Weights are zero"),
                        q("Which architecture introduced the attention mechanism widely?", 2, "The Transformer relies on self-attention instead of recurrence.", "RNN", "CNN", "Transformer", "Perceptron"),
                        q("What is reinforcement learning?", 0, "An agent learns actions by receiving rewards or penalties.", "Learning through rewards", "Learning from labels", "Learning from clusters", "Learning by memorising"),
                        q("What is a GAN?", 3, "A GAN trains a generator against a discriminator.", "A sorting model", "A database tool", "A general adaptive network", "Generative adversarial network"),
                        q("Which optimiser adapts learning rates per parameter?", 1, "Adam combines momentum and adaptive scaling.", "SGD only", "Adam", "Batch gradient only", "No optimiser"),
                        q("What is transfer learning?", 2, "Transfer learning reuses a pretrained model for a related task.", "Moving data between servers", "Copying code", "Reusing a pretrained model", "Changing the loss"),
                        q("What does dropout do during training?", 0, "Dropout randomly deactivates neurons to reduce overfitting.", "Deactivates random neurons", "Removes layers", "Doubles data", "Changes labels"),
                        q("Which metric balances precision and recall?", 1, "The F1 score is the harmonic mean of precision and recall.", "Accuracy", "F1 score", "Mean squared error", "AUC only"),
                        q("What is an embedding?", 3, "An embedding is a dense vector representation of an item.", "A database index", "A text file", "A label", "A dense vector representation"),
                        q("What is the bias-variance tradeoff?", 2, "Simpler models may underfit, while complex models may overfit.", "Speed versus memory", "Training versus testing", "Underfitting versus overfitting", "Accuracy versus precision")
                )
        ));

        all.put("cyber", levels(
                List.of(
                        q("What do the three letters in the CIA triad stand for?", 0, "Confidentiality, Integrity and Availability are the core security goals.", "Confidentiality, Integrity, Availability", "Control, Identity, Access", "Confidentiality, Identity, Audit", "Compliance, Integrity, Access"),
                        q("Which protocol secures traffic on the web?", 1, "HTTPS uses TLS to encrypt HTTP traffic.", "HTTP", "HTTPS", "FTP", "SMTP"),
                        q("What is a firewall?", 2, "A firewall filters network traffic based on rules.", "An antivirus", "A backup tool", "A traffic filter", "A database"),
                        q("What is phishing?", 3, "Phishing tricks users into revealing credentials or data.", "A slow network", "A disk error", "A password manager", "A fraudulent credential trick"),
                        q("Which software removes malicious programs?", 0, "Antivirus software detects and removes malware.", "Antivirus", "Compiler", "Browser", "Text editor"),
                        q("Which is a good password practice?", 1, "Long unique passwords reduce the chance of compromise.", "Reusing one password", "Using long unique passwords", "Sharing passwords", "Using a birthday"),
                        q("What does malware mean?", 2, "Malware is software designed to harm or exploit systems.", "Useful software", "System firmware", "Malicious software", "A security policy"),
                        q("Which factor is a password in authentication?", 0, "A password is something the user knows.", "Something you know", "Something you have", "Something you are", "Somewhere you are"),
                        q("What is encryption?", 3, "Encryption converts data into an unreadable form without a key.", "Deleting data", "Compressing data", "Sorting data", "Encoding data unreadably"),
                        q("Which port is normally used for HTTPS?", 1, "HTTPS commonly uses TCP port 443.", "80", "443", "22", "25")
                ),
                List.of(
                        q("What is a brute-force attack?", 0, "A brute-force attack tries many possible values until one works.", "Trying all possibilities", "Guessing once", "Deleting logs", "Changing DNS"),
                        q("What is SQL injection?", 2, "SQL injection inserts malicious SQL into an input that is trusted blindly.", "A slow query", "A database backup", "Malicious SQL in input", "A browser cache issue"),
                        q("What is two-factor authentication?", 3, "2FA requires two different kinds of verification.", "Two passwords only", "A longer password", "A security question only", "Two verification factors"),
                        q("What is a zero-day vulnerability?", 1, "It is a flaw unknown to the vendor and defenders.", "A patched flaw", "An unknown flaw", "A fake alert", "An expired certificate"),
                        q("Which hashing algorithm is designed for passwords?", 0, "bcrypt is slow by design and suits password storage.", "bcrypt", "MD5", "CRC32", "SHA-1 only"),
                        q("What is a man-in-the-middle attack?", 2, "The attacker secretly relays or changes communication between parties.", "A server crash", "An intercepted conversation", "A disk failure", "A backup error"),
                        q("What is the principle of least privilege?", 1, "Users should receive only the access they need.", "Give everyone admin rights", "Give minimum needed access", "Block all access", "Share one account"),
                        q("What does a VPN provide?", 3, "A VPN encrypts traffic through a tunnel over a public network.", "Faster DNS", "More RAM", "A firewall only", "An encrypted tunnel"),
                        q("Which attack floods a service with traffic?", 0, "A distributed denial-of-service attack overwhelms a service.", "DDoS", "XSS", "CSRF", "Phishing"),
                        q("What is a security audit?", 2, "An audit systematically reviews policies and controls.", "A virus scan only", "A password reset", "A systematic review", "A backup restore")
                ),
                List.of(
                        q("What does cross-site scripting allow?", 1, "XSS injects malicious scripts into pages viewed by others.", "File deletion", "Script injection", "Network flooding", "Database locking"),
                        q("Which AES mode also provides authentication?", 2, "AES-GCM provides both confidentiality and integrity.", "ECB", "CBC", "GCM", "CTR alone"),
                        q("What is a buffer overflow?", 3, "A buffer overflow writes beyond the allocated memory region.", "A slow buffer", "A network delay", "A cache miss", "Writing past allocated memory"),
                        q("What is Kerberos?", 0, "Kerberos is a ticket-based network authentication protocol.", "A ticket-based authentication protocol", "A hashing algorithm", "A firewall rule", "A backup format"),
                        q("Which standard covers information security management?", 1, "ISO 27001 defines an information security management system.", "ISO 9001", "ISO 27001", "ISO 14001", "ISO 45001"),
                        q("What is a honeypot?", 2, "A honeypot is a decoy system used to study attackers.", "A password vault", "A backup drive", "A decoy system", "A firewall rule"),
                        q("What does CSRF stand for?", 3, "CSRF means Cross-Site Request Forgery.", "Cross Server Request Filter", "Client Session Reset Flow", "Cross Site Response Format", "Cross-Site Request Forgery"),
                        q("Which hash algorithm is considered collision-broken?", 0, "MD5 is not safe where collision resistance matters.", "MD5", "SHA-256", "bcrypt", "SHA-3"),
                        q("What is threat modelling?", 1, "Threat modelling identifies and prioritises possible threats.", "Ignoring risks", "Identifying possible threats", "Deleting logs", "Buying hardware"),
                        q("What is the difference between a vulnerability and a threat?", 2, "A vulnerability is a weakness; a threat is something that could exploit it.", "They are synonyms", "Threat is a weakness", "Weakness versus possible exploit", "Vulnerability is an attack")
                )
        ));

        all.put("reasoning", levels(
                List.of(
                        q("If all cats are animals and Tom is a cat, what is Tom?", 1, "Tom belongs to the larger set of animals.", "A dog", "An animal", "A plant", "Unknown"),
                        q("What comes next in the sequence 2, 4, 6, 8?", 2, "The sequence increases by two each time.", "9", "11", "10", "12"),
                        q("Which number is even: 7, 9, 12, 15?", 0, "12 is divisible by two.", "12", "7", "9", "15"),
                        q("If A is greater than B and B is greater than C, which statement is true?", 3, "The greater-than relation is transitive.", "A is less than C", "B is greatest", "C is greater than A", "A is greater than C"),
                        q("Complete the series: Monday, Tuesday, Wednesday, ...", 1, "Thursday follows Wednesday.", "Friday", "Thursday", "Saturday", "Sunday"),
                        q("Which word is the opposite of up?", 2, "Down is the direct opposite of up.", "High", "Sideways", "Down", "Forward"),
                        q("If today is Friday, what day is tomorrow?", 0, "Saturday follows Friday.", "Saturday", "Thursday", "Sunday", "Monday"),
                        q("What comes next: A, C, E, G?", 3, "Letters skip one each time, so I follows G.", "F", "H", "J", "I"),
                        q("Which shape has exactly three sides?", 1, "A triangle has three sides.", "Square", "Triangle", "Circle", "Rectangle"),
                        q("If 5 times 3 is 15, what is 15 divided by 3?", 2, "Division reverses multiplication, giving 5.", "3", "15", "5", "45")
                ),
                List.of(
                        q("What comes next: 1, 4, 9, 16, ...?", 0, "These are squares of 1, 2, 3 and 4, so next is 25.", "25", "20", "24", "36"),
                        q("If PEN is coded as QFO, how is BOOK coded?", 1, "Each letter moves one step forward, giving CPPL.", "CPPL", "CPPM", "BPPL", "CQPL"),
                        q("Which is equivalent to: if it rains, the ground gets wet?", 3, "The contrapositive is logically equivalent.", "If ground is wet, it rained", "If it does not rain, ground is dry", "Ground wet causes rain", "If ground is not wet, it did not rain"),
                        q("Which number is not prime: 11, 13, 17, 19, 23, 27?", 2, "27 is divisible by three.", "13", "17", "27", "23"),
                        q("Complete the analogy: Doctor is to Hospital as Teacher is to ...?", 1, "A teacher typically works in a school.", "Hospital", "School", "Court", "Office"),
                        q("In a row of 20 people, Ravi is 12th from the left. What is his position from the right?", 0, "From the right it is 20 minus 12 plus 1, which is 9th.", "9th", "8th", "10th", "11th"),
                        q("What comes next: 3, 6, 12, 24, ...?", 3, "Each term doubles, so the next is 48.", "36", "30", "42", "48"),
                        q("If south becomes north, what does west become?", 2, "All directions rotate by 180 degrees, so west becomes east.", "North", "South", "East", "West"),
                        q("Given some birds are parrots, which statement must follow?", 1, "The statement implies some parrots are birds.", "All parrots are birds", "Some parrots are birds", "No birds are parrots", "All birds are parrots"),
                        q("If CAT is coded as DBU, how is DOG coded?", 0, "Each letter shifts one place forward, giving EPH.", "EPH", "EPI", "FPH", "DOH")
                ),
                List.of(
                        q("What comes next: 2, 6, 12, 20, 30, ...?", 1, "Differences are 4, 6, 8, 10, so next difference is 12 giving 42.", "40", "42", "44", "36"),
                        q("If 3x plus 2 equals 11, what is x?", 2, "Subtract 2 then divide by 3, so x is 3.", "2", "4", "3", "5"),
                        q("All roses are flowers; some flowers are red. Which conclusion is valid?", 3, "No conclusion about roses being red necessarily follows.", "All roses are red", "No roses are red", "Some roses are red", "Nothing definite about roses"),
                        q("A is taller than B, B taller than C, C taller than D. Who is shortest?", 0, "Ordering by height puts D last.", "D", "C", "B", "A"),
                        q("Which number is the odd one out: 2, 3, 5, 7, 11, 13, 15?", 3, "All except 15 are prime.", "7", "11", "13", "15"),
                        q("If RED is coded as SFE and BLUE as CMVF, how is GREEN coded?", 1, "Every letter shifts one step forward, giving HSFFO.", "HSFFN", "HSFFO", "HSFEO", "HSGGO"),
                        q("At 3:15, what is the smaller angle between the clock hands?", 2, "The minute hand is at 90 degrees and hour hand at 97.5 degrees, so the gap is 7.5 degrees.", "0 degrees", "15 degrees", "7.5 degrees", "30 degrees"),
                        q("Which statement is a tautology?", 0, "P or not P is always true.", "P or not P", "P and not P", "P implies not P", "P equals not P"),
                        q("No squares are circles. Which conclusion is valid?", 1, "The relation is symmetric, so no circles are squares.", "All circles are squares", "No circles are squares", "Some squares are circles", "All squares are circles"),
                        q("What comes next: 1, 1, 2, 3, 5, 8, ...?", 3, "Each term is the sum of the previous two, giving 13.", "10", "11", "12", "13")
                )
        ));

        all.put("math", levels(
                List.of(
                        q("What is 7 times 8?", 1, "Seven multiplied by eight is 56.", "48", "56", "64", "54"),
                        q("What is the square root of 81?", 2, "Nine times nine equals 81.", "7", "8", "9", "10"),
                        q("What is 15 percent of 200?", 0, "Fifteen percent of 200 is 30.", "30", "25", "35", "40"),
                        q("Which of these is a prime number?", 3, "17 has no divisors other than 1 and itself.", "12", "18", "21", "17"),
                        q("What is the area of a rectangle 5 cm by 4 cm?", 1, "Area is length times width, so 20 square centimetres.", "9 cm2", "20 cm2", "18 cm2", "10 cm2"),
                        q("What is the approximate value of pi?", 2, "Pi is approximately 3.14159.", "2.14", "3.00", "3.14", "4.14"),
                        q("Solve for x: x plus 5 equals 12.", 0, "Subtract 5 from both sides, so x is 7.", "7", "17", "5", "6"),
                        q("What is 2 raised to the power 5?", 3, "Two multiplied by itself five times is 32.", "10", "16", "24", "32"),
                        q("Which angle measures exactly 90 degrees?", 1, "A right angle is 90 degrees.", "Acute", "Right", "Obtuse", "Straight"),
                        q("What is the sum of interior angles of a triangle?", 2, "The three interior angles always sum to 180 degrees.", "90 degrees", "120 degrees", "180 degrees", "360 degrees")
                ),
                List.of(
                        q("What is the derivative of x squared?", 0, "Using the power rule, the derivative is 2x.", "2x", "x", "x cubed", "2"),
                        q("What is the mean of 2, 4, 6 and 8?", 1, "The sum is 20 and there are 4 values, so the mean is 5.", "4", "5", "6", "20"),
                        q("What does the Pythagorean theorem state?", 3, "In a right triangle, a squared plus b squared equals c squared.", "a plus b equals c", "a times b equals c", "a squared minus b squared", "a squared plus b squared equals c squared"),
                        q("What is the probability of heads on a fair coin?", 2, "There are two equally likely outcomes, so the probability is 1/2.", "0", "1", "1/2", "2"),
                        q("What is the factorial of 5?", 0, "5 factorial is 5 times 4 times 3 times 2 times 1, which is 120.", "120", "60", "25", "15"),
                        q("Which number is divisible by 3?", 1, "The digits of 123 sum to 6, which is divisible by 3.", "122", "123", "124", "125"),
                        q("What is the slope of the line y equals 2x plus 3?", 2, "In slope-intercept form, the coefficient of x is the slope.", "3", "1", "2", "5"),
                        q("What is the area of a circle with radius r?", 0, "Area equals pi times radius squared.", "pi r squared", "2 pi r", "pi r", "r squared"),
                        q("Solve for x: 3x equals 21.", 3, "Divide both sides by 3, so x is 7.", "3", "18", "24", "7"),
                        q("What is the integral of 2x with respect to x?", 1, "Integrating gives x squared plus a constant.", "x", "x squared plus C", "2", "2x squared")
                ),
                List.of(
                        q("What is the approximate value of e?", 2, "Eulers number is about 2.71828.", "1.618", "3.142", "2.718", "0.577"),
                        q("What is the determinant of the matrix with rows 1,2 and 3,4?", 0, "The determinant is 1 times 4 minus 2 times 3, which is minus 2.", "-2", "2", "10", "-10"),
                        q("Which theorem links differentiation and integration?", 1, "The Fundamental Theorem of Calculus connects the two operations.", "Pythagoras theorem", "Fundamental Theorem of Calculus", "Bayes theorem", "Mean Value theorem"),
                        q("What is the sum of the first n natural numbers?", 3, "The formula is n times n plus 1 divided by 2.", "n squared", "n times n minus 1", "2n", "n(n+1)/2"),
                        q("What is the complex conjugate of 3 plus 4i?", 0, "Change the sign of the imaginary part to get 3 minus 4i.", "3 minus 4i", "minus 3 plus 4i", "minus 3 minus 4i", "4 plus 3i"),
                        q("What is log base 10 of 1000?", 1, "Ten raised to the power 3 is 1000.", "2", "3", "4", "100"),
                        q("A right triangle has legs 3 and 4. What is the hypotenuse?", 2, "By Pythagoras, the hypotenuse is 5.", "6", "7", "5", "12"),
                        q("What does standard deviation measure?", 0, "It measures how spread out values are around the mean.", "Spread of data", "The average", "The median", "The maximum"),
                        q("What is the limit of sin x divided by x as x approaches 0?", 3, "The standard limit equals 1.", "0", "Infinity", "Undefined", "1"),
                        q("What is a matrix with determinant zero called?", 1, "Such a matrix is singular and has no inverse.", "Identity", "Singular", "Orthogonal", "Symmetric")
                )
        ));

        all.put("science", levels(
                List.of(
                        q("What is the chemical formula for water?", 0, "Each water molecule has two hydrogen atoms and one oxygen atom.", "H2O", "CO2", "O2", "NaCl"),
                        q("Which planet is closest to the Sun?", 1, "Mercury orbits nearest to the Sun.", "Venus", "Mercury", "Earth", "Mars"),
                        q("What is the SI unit of force?", 2, "Force is measured in newtons.", "Joule", "Watt", "Newton", "Pascal"),
                        q("Which gas is most abundant in Earth's atmosphere?", 3, "Nitrogen makes up about 78 percent of the atmosphere.", "Oxygen", "Carbon dioxide", "Argon", "Nitrogen"),
                        q("Which device converts chemical energy into electrical energy?", 0, "A battery converts chemical energy to electricity.", "Battery", "Motor", "Lamp", "Heater"),
                        q("What is the process by which plants make food?", 1, "Photosynthesis uses light to make glucose.", "Respiration", "Photosynthesis", "Evaporation", "Condensation"),
                        q("Which part of a cell contains most of its DNA?", 2, "The nucleus stores the cell's genetic material.", "Ribosome", "Cytoplasm", "Nucleus", "Membrane"),
                        q("What is the unit of electric current?", 0, "Current is measured in amperes.", "Ampere", "Volt", "Ohm", "Coulomb"),
                        q("Which gas do humans mainly breathe in?", 3, "The air we breathe is mostly nitrogen, with about 21 percent oxygen.", "Hydrogen", "Helium", "Carbon dioxide", "Nitrogen"),
                        q("What does a thermometer measure?", 1, "A thermometer measures temperature.", "Pressure", "Temperature", "Mass", "Volume")
                ),
                List.of(
                        q("What is the approximate speed of light in a vacuum?", 2, "Light travels about 300 million metres per second.", "3 x 10 to the 6 m/s", "3 x 10 to the 7 m/s", "3 x 10 to the 8 m/s", "3 x 10 to the 9 m/s"),
                        q("Which subatomic particle has a negative charge?", 0, "Electrons carry a negative charge.", "Electron", "Proton", "Neutron", "Photon"),
                        q("What is the formula linking force, mass and acceleration?", 1, "Newtons second law states force equals mass times acceleration.", "F = m/a", "F = ma", "F = a/m", "F = m plus a"),
                        q("Which layer of the Earth is the innermost?", 3, "The inner core lies at the centre of the Earth.", "Crust", "Mantle", "Outer core", "Inner core"),
                        q("What is the main job of a transistor?", 2, "Transistors amplify or switch electronic signals.", "Store data only", "Generate light only", "Amplify or switch signals", "Measure temperature"),
                        q("What is the chemical symbol for iron?", 0, "Iron is Fe, from the Latin ferrum.", "Fe", "Ir", "I", "In"),
                        q("Which of these is a renewable energy source?", 1, "Solar power is renewable because sunlight is naturally replenished.", "Coal", "Solar", "Natural gas", "Oil"),
                        q("What is the change of a liquid into a gas called?", 3, "Evaporation turns a liquid into vapour.", "Condensation", "Freezing", "Melting", "Evaporation"),
                        q("Who proposed the special theory of relativity?", 2, "Albert Einstein published special relativity in 1905.", "Isaac Newton", "Niels Bohr", "Albert Einstein", "Galileo Galilei"),
                        q("What is the SI unit of power?", 0, "Power is measured in watts.", "Watt", "Joule", "Newton", "Ampere")
                ),
                List.of(
                        q("What is the half-life of a radioactive isotope?", 1, "It is the time for half the radioactive nuclei to decay.", "Time for all nuclei to decay", "Time for half the nuclei to decay", "Time for one nucleus to decay", "Time to become stable"),
                        q("Which force keeps planets in orbit around the Sun?", 2, "Gravity provides the centripetal force for orbits.", "Magnetism", "Friction", "Gravity", "Tension"),
                        q("What does the Pauli exclusion principle state?", 0, "No two electrons in an atom can share the same set of quantum numbers.", "Electrons must be equal", "No two electrons share all quantum numbers", "Electrons repel only", "Electrons have no spin"),
                        q("Which of these particles is a boson?", 3, "The photon is a force-carrying boson.", "Electron", "Proton", "Neutron", "Photon"),
                        q("What is the Doppler effect?", 1, "It is a change in observed frequency due to relative motion.", "A change in mass", "A frequency shift from motion", "A type of refraction", "A nuclear decay"),
                        q("What does entropy measure in thermodynamics?", 2, "Entropy measures disorder or randomness.", "Temperature", "Pressure", "Disorder", "Volume"),
                        q("Which law states every action has an equal and opposite reaction?", 0, "Newtons third law describes action and reaction pairs.", "Newtons third law", "Newtons first law", "Newtons second law", "Archimedes principle"),
                        q("What is a semiconductor?", 3, "A semiconductor has conductivity between a conductor and an insulator.", "A perfect insulator", "A superconductor", "A metal only", "A material with intermediate conductivity"),
                        q("What is the molecular formula of glucose?", 1, "Glucose has six carbon, twelve hydrogen and six oxygen atoms.", "C6H10O5", "C6H12O6", "C12H22O11", "C5H10O5"),
                        q("Why does the daytime sky look blue?", 2, "Rayleigh scattering scatters short blue wavelengths more strongly.", "Blue oceans reflect", "Ozone is blue", "Rayleigh scattering", "Stars emit blue light")
                )
        ));

        return all;
    }

    static final class Question {
        final String text;
        final String[] options;
        final int correct;
        final String explanation;

        Question(String text, int correct, String explanation, String... options) {
            this.text = text;
            this.correct = correct;
            this.explanation = explanation;
            this.options = options;
        }
    }

    static final class Session {
        final String id = UUID.randomUUID().toString();
        final String category;
        final String difficulty;
        final long started = System.currentTimeMillis();
        final Map<Integer, Integer> answers = new HashMap<>();
        long finished;
        boolean submitted;

        Session(String category, String difficulty) {
            this.category = category;
            this.difficulty = difficulty;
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

        private char peek() {
            if (pos >= source.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            return source.charAt(pos);
        }

        private char take() {
            if (pos >= source.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            return source.charAt(pos++);
        }

        private Object readValue() {
            skipSpace();
            return switch (peek()) {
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
            if (peek() == '}') { pos++; return map; }
            while (true) {
                skipSpace();
                String key = readString();
                skipSpace();
                if (take() != ':') throw new IllegalArgumentException("Expected colon in JSON");
                map.put(key, readValue());
                skipSpace();
                char separator = take();
                if (separator == '}') return map;
                if (separator != ',') throw new IllegalArgumentException("Expected comma or closing brace");
            }
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++;
            skipSpace();
            if (peek() == ']') { pos++; return list; }
            while (true) {
                list.add(readValue());
                skipSpace();
                char separator = take();
                if (separator == ']') return list;
                if (separator != ',') throw new IllegalArgumentException("Expected comma or closing bracket");
            }
        }

        private String readString() {
            if (take() != '"') throw new IllegalArgumentException("Expected string");
            StringBuilder result = new StringBuilder();
            while (true) {
                char c = take();
                if (c == '"') return result.toString();
                if (c != '\\') { result.append(c); continue; }
                char escape = take();
                switch (escape) {
                    case '"', '\\', '/' -> result.append(escape);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u' -> {
                        if (pos + 4 > source.length()) throw new IllegalArgumentException("Invalid unicode escape");
                        result.append((char) Integer.parseInt(source.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("Invalid escape");
                }
            }
        }

        private Long readNumber() {
            int start = pos;
            if (peek() == '-') pos++;
            while (pos < source.length() && Character.isDigit(source.charAt(pos))) pos++;
            if (start == pos || (pos == start + 1 && source.charAt(start) == '-')) {
                throw new IllegalArgumentException("Invalid number");
            }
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
            if (value == null) return "null";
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
