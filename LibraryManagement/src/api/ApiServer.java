package api;

import DBConnection.MongoConnect;
import Model.Book;
import Model.BookDAO;
import Model.BookDAOImpl;
import Model.BorrowingDAO;
import Model.BorrowingDAOImpl;
import Model.Admin;
import Model.Librarian;
import Model.User;
import Model.UserDAO;
import Model.UserDAOImpl;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bson.Document;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * HTTP/JSON API bridge over the existing MongoDB DAOs (JDK HttpServer, no
 * extra dependencies). This is what the React frontend talks to â€” all data
 * comes from MongoDB `library_db` (see .env / DbConfig), nothing is static.
 *
 * Contract: see Library_application/docs/BACKEND_API.md.
 * Run:  java --module-path "bin;lib\*" --module LibraryManagement/api.ApiServer
 * Port: API_PORT env var / -Dapi.port / first arg (default 8080).
 *
 * Note: no authentication tokens yet â€” role checks happen in the UI; add
 * real auth before exposing this beyond localhost (see BACKEND_API.md).
 */
public class ApiServer {
    private final BookDAO bookDAO = new BookDAOImpl();
    private final UserDAO userDAO = new UserDAOImpl();
    private final BorrowingDAO borrowingDAO = new BorrowingDAOImpl(userDAO, bookDAO);
    private final MongoCollection<Document> borrowings =
            MongoConnect.getInstance().collection(MongoConnect.BORROWED_BOOKS);
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> RATE = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean rateLimited(String key, int limit, long windowMs) {
        long now = System.currentTimeMillis();
        long[] slot = RATE.computeIfAbsent(key, k -> new long[]{now, 0});
        synchronized (slot) {
            if (now - slot[0] > windowMs) { slot[0] = now; slot[1] = 0; }
            slot[1]++;
            return slot[1] > limit;
        }
    }

    public static void main(String[] args) throws Exception {
        int port = 8080;
        String envPort = System.getenv("API_PORT");
        if (envPort != null && !envPort.isBlank()) {
            port = Integer.parseInt(envPort.trim());
        } else if (System.getProperty("api.port") != null) {
            port = Integer.parseInt(System.getProperty("api.port"));
        } else if (args.length > 0) {
            port = Integer.parseInt(args[0]);
        }
        ApiServer api = new ApiServer();
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api/", api::route);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        // Maintenance performs several MongoDB scans/writes. Running it on every
        // request added ~1s of Atlas round-trips to even /api/stats; run it in a
        // background loop instead so request threads only do requested work.
        java.util.concurrent.ScheduledExecutorService maintenance =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor((runnable) -> {
                    Thread thread = new Thread(runnable, "library-maintenance");
                    thread.setDaemon(true);
                    return thread;
                });
        Runnable maintenanceTask = () -> {
            try {
                api.expireBorrowRequests();
                api.runReminders();
            } catch (Exception ignored) {
                // Maintenance must never affect API availability.
            }
        };
        maintenance.submit(maintenanceTask);
        maintenance.scheduleAtFixedRate(maintenanceTask, 5, 5, java.util.concurrent.TimeUnit.MINUTES);

        System.out.println("Library API listening on http://localhost:" + port + "/api/ (MongoDB library_db)");
    }

    private void route(HttpExchange exchange) {
        try {
            cors(exchange);
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                send(exchange, 204, "");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String ip = exchange.getRemoteAddress() == null ? "unknown" : exchange.getRemoteAddress().getAddress().getHostAddress();
            if (path.startsWith("/api/auth/") && rateLimited("auth:" + ip, 30, 60_000)) {
                send(exchange, 429, Json.message("Too many requests. Please wait a moment and try again."));
                return;
            }
            Map<String, Object> body = readBody(exchange);
            // Borrow-request expiry and reminder generation run on a background
            // schedule (see main) instead of adding DB scans to every request.

            // --- Public stats (for login screen) ---
            if (path.equals("/api/stats") && method.equals("GET")) {
                long booksCount = MongoConnect.getInstance().collection(MongoConnect.BOOKS).countDocuments();
                long usersCount = MongoConnect.getInstance().collection(MongoConnect.USERS).countDocuments();
                send(exchange, 200, "{\"books\":" + booksCount + ",\"users\":" + usersCount + "}");
            // --- Books ---
            } else if (path.equals("/api/books/shelf") && method.equals("GET")) {
                String name = queryParam(exchange, "name");
                send(exchange, 200, "{\"shelfNo\":" + userDAO.getSelfNoByBookName(name) + "}");
            } else if (path.equals("/api/books") && method.equals("GET")) {
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                for (Book book : bookDAO.getAllBooks()) {
                    if (!first) json.append(',');
                    json.append(bookJson(book));
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.equals("/api/books") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: librarian/admin access required.")); return; }
                String v = validateBookBody(body); if (v != null) { send(exchange, 400, Json.message(v)); return; }
                String msg = bookDAO.addBook(bookFromBody(body, 0));
                send(exchange, msg != null && msg.toLowerCase().contains("success") ? 200 : 400, Json.message(msg));
            } else if (path.startsWith("/api/books/") && method.equals("PUT")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: librarian/admin access required.")); return; }
                int id; try { id = Integer.parseInt(path.substring("/api/books/".length())); } catch (NumberFormatException ex) { send(exchange, 400, Json.message("Invalid book id.")); return; }
                String v = validateBookBody(body); if (v != null) { send(exchange, 400, Json.message(v)); return; }
                String msg = bookDAO.updateBook(bookFromBody(body, id));
                send(exchange, msg != null && msg.toLowerCase().contains("success") ? 200 : 400, Json.message(msg));
            } else if (path.startsWith("/api/books/") && method.equals("GET")) {
                int id; try { id = Integer.parseInt(path.substring("/api/books/".length())); } catch (NumberFormatException ex) { send(exchange, 400, Json.message("Invalid book id.")); return; }
                Book book = bookDAO.getBookById(id);
                if (book == null) {
                    send(exchange, 404, Json.message("Book not found with ID: " + id));
                } else {
                    send(exchange, 200, bookJson(book));
                }
            } else if (path.startsWith("/api/books/") && method.equals("DELETE")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: librarian/admin access required.")); return; }
                int id; try { id = Integer.parseInt(path.substring("/api/books/".length())); } catch (NumberFormatException ex) { send(exchange, 400, Json.message("Invalid book id.")); return; }
                String msg = bookDAO.removeBookById(id);
                send(exchange, msg != null && msg.toLowerCase().contains("success") ? 200 : 400, Json.message(msg));
            // --- Auth / users ---
            } else if (path.equals("/api/users") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                String role = claims.get("role");
                boolean isAdmin = "Admin".equalsIgnoreCase(role);
                boolean isLib = "Librarian".equalsIgnoreCase(role);
                if (!isAdmin && !isLib) { send(exchange, 403, Json.message("Forbidden.")); return; }
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                for (Document d : MongoConnect.getInstance().collection(MongoConnect.USERS).find()) {
                    String r = d.getString("role");
                    // Librarian sees only normal users; Admin sees everyone.
                    if (isLib && !"User".equalsIgnoreCase(r)) continue;
                    if (!first) json.append(',');
                    json.append(userJsonDoc(d));
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.equals("/api/auth/login") && method.equals("POST")) {
                User user = userDAO.loginUser(Json.getString(body, "email"), Json.getString(body, "password"));
                if (user == null) {
                    send(exchange, 401, Json.message("Login failed. Check your email and password."));
                } else {
                    String role = roleOf(user);
                    String token = SecurityUtil.issueToken(user.getUserId(), role);
                    Document doc = MongoConnect.getInstance().collection(MongoConnect.USERS).find(Filters.eq("userId", user.getUserId())).first();
                    String userJson = doc != null ? userJsonDoc(doc) : userJson(user);
                    send(exchange, 200, "{\"token\":" + Json.quote(token) + ",\"user\":" + userJson + "}");
                }
            } else if (path.equals("/api/auth/me") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange);
                if (claims == null) return;
                Document doc = MongoConnect.getInstance().collection(MongoConnect.USERS).find(Filters.eq("userId", claimUserId(claims))).first();
                if (doc == null) { send(exchange, 401, Json.message("Session is no longer valid.")); }
                else { send(exchange, 200, "{\"user\":" + userJsonDoc(doc) + "}"); }
            } else if (path.equals("/api/users/me/profile") && method.equals("PUT")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                String img = Json.getString(body, "profileImage");
                if (img.isBlank()) { send(exchange, 400, Json.message("No image provided.")); return; }
                if (img.length() > 350000) { send(exchange, 400, Json.message("Image is too large. Please use an image under 250 KB.")); return; }
                MongoConnect.getInstance().collection(MongoConnect.USERS).updateOne(
                        Filters.eq("userId", claimUserId(claims)),
                        Updates.combine(Updates.set("profileImage", img), Updates.set("updatedAt", new Date())));
                send(exchange, 200, Json.message("Profile photo updated."));
            } else if (path.equals("/api/auth/register") && method.equals("POST")) {
                String requestedRole = Json.getString(body, "role");
                String regName = Json.getString(body, "userName").trim();
                String regEmail = Json.getString(body, "email").trim().toLowerCase();
                String regPassword = Json.getString(body, "password");
                if (regName.isBlank() || regName.length() < 2 || regName.length() > 80) { send(exchange, 400, Json.message("Name must be between 2 and 80 characters.")); return; }
                if (!regEmail.matches("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) { send(exchange, 400, Json.message("A valid email address is required.")); return; }
                if (regPassword == null || regPassword.length() < 4 || regPassword.length() > 128) { send(exchange, 400, Json.message("Password must be at least 4 characters.")); return; }
                boolean bootstrap = userDAO.getAllUsers().isEmpty();
                // Bootstrap: first ever account can become Admin.
                if (bootstrap && ("Librarian".equalsIgnoreCase(requestedRole) || "Admin".equalsIgnoreCase(requestedRole))) {
                    User user = new User(0, regName, regEmail, "Admin");
                    int id = userDAO.registerUser(user, regPassword);
                    if (id == -2) { send(exchange, 409, Json.message("User already exists")); return; }
                    if (id <= 0) { send(exchange, 500, Json.message("Registration failed. Please try again.")); return; }
                    String token = SecurityUtil.issueToken(id, "Admin");
                    send(exchange, 200, "{\"userId\":" + id + ",\"token\":" + Json.quote(token) + ",\"message\":" + Json.quote("Admin account created (first account).") + "}");
                } else {
                    // Normal registration: always create as User. Librarian role requires admin approval.
                    User user = new User(0, regName, regEmail, "User");
                    int id = userDAO.registerUser(user, regPassword);
                    if (id == -2) { send(exchange, 409, Json.message("User already exists")); return; }
                    if (id <= 0) { send(exchange, 500, Json.message("Registration failed. Please try again.")); return; }
                    String msg = "Registered successfully.";
                    if ("Librarian".equalsIgnoreCase(requestedRole)) {
                        MongoConnect.getInstance().collection(MongoConnect.USERS)
                                .updateOne(Filters.eq("userId", id), Updates.set("librarianRequestStatus", "pending"));
                        // Notify all admins.
                        for (Document a : MongoConnect.getInstance().collection(MongoConnect.USERS).find(Filters.eq("role", "Admin"))) {
                            notify(BookDAOImpl.intVal(a, "userId"), "librarian_request",
                                    "Librarian access requested by " + regName + " (" + regEmail + ").");
                        }
                        notify(id, "librarian_request", "Your librarian access request is pending admin approval. You can use the app as a member for now.");
                        logActivity(id, "LIBRARIAN_REQUEST", "Requested librarian access");
                        msg = "Account created. Librarian access request sent to admin for approval. You can log in as a member for now.";
                    }
                    String token = SecurityUtil.issueToken(id, "User");
                    send(exchange, 200, "{\"userId\":" + id + ",\"token\":" + Json.quote(token) + ",\"message\":" + Json.quote(msg) + "}");
                }
            } else if (path.equals("/api/auth/change-password") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                String email = Json.getString(body, "email");
                User me = userDAO.getUserById(claimUserId(claims));
                if (me == null) { send(exchange, 401, Json.message("Session is no longer valid.")); return; }
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !me.getEmail().equalsIgnoreCase(email)) {
                    send(exchange, 403, Json.message("Forbidden: you can only change your own password."));
                    return;
                }
                String msg = userDAO.ChangePassword(email, Json.getString(body, "oldPassword"), Json.getString(body, "newPassword"));
                send(exchange, 200, Json.message(msg));
            // --- Borrowing ---
            } else if (path.equals("/api/borrowings") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                String userIdParam = queryParam(exchange, "userId");
                boolean isLib = "Librarian".equalsIgnoreCase(claims.get("role")) || "Admin".equalsIgnoreCase(claims.get("role"));
                if (!isLib) { userIdParam = String.valueOf(claimUserId(claims)); }
                Iterable<Document> docs = userIdParam.isBlank()
                        ? borrowings.find()
                        : borrowings.find(Filters.eq("userId", Integer.parseInt(userIdParam)));
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                for (Document doc : docs) {
                    if (!first) json.append(',');
                    json.append(borrowingJson(doc));
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.equals("/api/borrowings/borrow") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int uid = Json.getInt(body, "userId", 0);
                int bookId = Json.getInt(body, "bookId", 0);
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role")) && uid != claimUserId(claims)) { send(exchange,403,Json.message("Forbidden: cannot borrow for another user.")); return; }
                Book b = bookDAO.getBookById(bookId);
                if (b == null) { send(exchange, 404, Json.message("Book not found.")); return; }
                if (b.getTotalBook() <= 0) { send(exchange, 409, Json.message("Sorry, this book is out of stock. You can reserve it.")); return; }
                // basic checks
                MongoCollection<Document> bor = MongoConnect.getInstance().collection(MongoConnect.BORROWED_BOOKS);
                Document unpaid = bor.find(Filters.and(Filters.eq("userId", uid), Filters.eq("isPaid", false), Filters.gt("feesAmount", 0))).first();
                if (unpaid != null) { send(exchange, 409, Json.message("You have unpaid fees. Please pay them before borrowing another book.")); return; }
                Document activeSame = bor.find(Filters.and(Filters.eq("userId",uid), Filters.eq("bookId",bookId), Filters.eq("isReturned",false))).first();
                if (activeSame != null) { send(exchange, 409, Json.message("You already have an active borrowing for this book.")); return; }
                long activeCount = bor.countDocuments(Filters.and(Filters.eq("userId", uid), Filters.eq("isReturned", false)));
                if (activeCount >= 5) { send(exchange, 400, Json.message("Borrowing limit reached. Maximum 5 active borrowings allowed.")); return; }
                MongoCollection<Document> reqs = MongoConnect.getInstance().collection(MongoConnect.BORROW_REQUESTS);
                Document pending = reqs.find(Filters.and(Filters.eq("userId",uid), Filters.eq("bookId",bookId), Filters.eq("status","PENDING"), Filters.gt("expiresAt", new Date()))).first();
                if (pending != null) { send(exchange, 409, Json.message("Borrow request already pending for this book. Waiting for librarian/admin approval.")); return; }
                int reqId = MongoConnect.getInstance().nextId(MongoConnect.BORROW_REQUESTS, "requestId");
                Date now = new Date(); Date exp = new Date(now.getTime() + REQUEST_TTL_MS);
                reqs.insertOne(new Document().append("requestId", reqId).append("userId", uid).append("bookId", bookId)
                        .append("status","PENDING").append("requestedAt", now).append("expiresAt", exp)
                        .append("resolvedAt", null).append("resolvedBy", 0).append("note",""));
                logActivity(uid, "BORROW_REQUEST", "Requested to borrow book #" + bookId);
                notify(uid, "borrow_request", "Borrow request sent for \"" + b.getBookName() + "\". Waiting for librarian/admin approval (expires in 24 hours).");
                notifyStaff("borrow_request", "Borrow request #" + reqId + ": " + (claims.get("role")==null?"A member":"A member") + " requested \"" + b.getBookName() + "\". Approve or reject.");
                send(exchange, 200, "{\"requestId\":" + reqId + ",\"message\":" + Json.quote("Borrow request sent to librarian/admin for approval. It will expire in 24 hours if no action is taken.") + "}");
            } else if (path.equals("/api/borrowings/return") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int uid = Json.getInt(body, "userId", 0);
                int bookId = Json.getInt(body, "bookId", 0);
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role")) && uid != claimUserId(claims)) { send(exchange,403,Json.message("Forbidden: cannot return for another user.")); return; }
                String msg = borrowingDAO.returnBook(bookId, uid);
                if (msg.toLowerCase().contains("success")) {
                    logActivity(uid, "RETURN", "Returned book #" + bookId);
                    Book b = bookDAO.getBookById(bookId);
                    notify(uid, "return", "Return recorded for \"" + (b==null?("Book #"+bookId):b.getBookName()) + "\". " + msg);
                    // Notify next reservation holder (if any)
                    MongoCollection<Document> resCol = MongoConnect.getInstance().collection(MongoConnect.RESERVATIONS);
                    Document next = resCol.find(Filters.and(Filters.eq("bookId", bookId), Filters.eq("status", "ACTIVE"))).sort(new Document("queuePosition", 1)).first();
                    if (next != null) {
                        int nextUser = BookDAOImpl.intVal(next, "userId");
                        notify(nextUser, "reservation_available", "A book you reserved (\"" + (b==null?("Book #"+bookId):b.getBookName()) + "\") is now available.");
                        resCol.updateOne(Filters.eq("_id", next.getObjectId("_id")), Updates.set("status", "NOTIFIED"));
                    }
                }
                send(exchange, 200, Json.message(msg));
            } else if (path.equals("/api/borrowings/pay-fees") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int uid = Json.getInt(body, "userId", 0);
                int bookId = Json.getInt(body, "bookId", 0);
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role")) && uid != claimUserId(claims)) { send(exchange,403,Json.message("Forbidden: cannot pay fees for another user.")); return; }
                String msg = borrowingDAO.payFees(uid, bookId, Json.getInt(body, "amount", 0));
                boolean ok = msg != null && msg.toLowerCase().contains("successful");
                if (ok) {
                    logActivity(uid, "FEE_PAYMENT", "Paid fees for book #" + bookId);
                    notify(uid, "fee_payment", msg);
                }
                int status = ok ? 200 : (msg != null && msg.toLowerCase().contains("already")) ? 409 : 400;
                send(exchange, status, Json.message(msg));
            // --- Borrow requests (librarian/admin approval) ---
            } else if (path.equals("/api/borrow-requests") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                boolean staff = "Librarian".equalsIgnoreCase(claims.get("role")) || "Admin".equalsIgnoreCase(claims.get("role"));
                MongoCollection<Document> reqs = MongoConnect.getInstance().collection(MongoConnect.BORROW_REQUESTS);
                Iterable<Document> docs = staff ? reqs.find().sort(new Document("requestId",-1))
                        : reqs.find(Filters.eq("userId", claimUserId(claims))).sort(new Document("requestId",-1));
                StringBuilder json = new StringBuilder("["); boolean first=true;
                for (Document d : docs) { if(!first) json.append(','); json.append(borrowRequestJson(d)); first=false; }
                send(exchange, 200, json.append(']').toString());
            } else if (path.startsWith("/api/borrow-requests/") && path.endsWith("/approve") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: staff access required.")); return; }
                int rid; try { rid = Integer.parseInt(path.substring("/api/borrow-requests/".length(), path.length()-"/approve".length())); } catch (NumberFormatException ex) { send(exchange,400,Json.message("Invalid request id.")); return; }
                MongoCollection<Document> reqs = MongoConnect.getInstance().collection(MongoConnect.BORROW_REQUESTS);
                Document req = reqs.find(Filters.eq("requestId", rid)).first();
                if (req == null) { send(exchange,404,Json.message("Request not found.")); return; }
                if (!"PENDING".equals(req.getString("status"))) { send(exchange,409,Json.message("Request is already " + req.getString("status") + ".")); return; }
                if (req.getDate("expiresAt") != null && req.getDate("expiresAt").before(new Date())) {
                    reqs.updateOne(Filters.eq("_id", req.getObjectId("_id")), Updates.combine(Updates.set("status","EXPIRED"), Updates.set("resolvedAt", new Date()), Updates.set("note","Auto-expired after 24 hours")));
                    send(exchange,409,Json.message("Request has expired (24 hour limit).")); return;
                }
                int uid = BookDAOImpl.intVal(req, "userId");
                int bookId = BookDAOImpl.intVal(req, "bookId");
                String msg = borrowingDAO.borrowBook(bookId, uid);
                if (msg.toLowerCase().contains("success")) {
                    reqs.updateOne(Filters.eq("_id", req.getObjectId("_id")), Updates.combine(
                            Updates.set("status","APPROVED"), Updates.set("resolvedAt", new Date()), Updates.set("resolvedBy", claimUserId(claims)), Updates.set("note","Approved")));
                    Book b = bookDAO.getBookById(bookId);
                    notify(uid, "borrow_approved", "Your borrow request for \"" + (b==null?("Book #"+bookId):b.getBookName()) + "\" was approved. The book is now borrowed (due in 14 days).");
                    logActivity(claimUserId(claims), "APPROVE_BORROW", "Approved borrow request #" + rid);
                    send(exchange,200,Json.message("Borrow request approved. Book has been issued to the member."));
                } else {
                    send(exchange,400,Json.message("Cannot approve: " + msg));
                }
            } else if (path.startsWith("/api/borrow-requests/") && path.endsWith("/reject") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Librarian".equalsIgnoreCase(claims.get("role")) && !"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: staff access required.")); return; }
                int rid; try { rid = Integer.parseInt(path.substring("/api/borrow-requests/".length(), path.length()-"/reject".length())); } catch (NumberFormatException ex) { send(exchange,400,Json.message("Invalid request id.")); return; }
                MongoCollection<Document> reqs = MongoConnect.getInstance().collection(MongoConnect.BORROW_REQUESTS);
                Document req = reqs.find(Filters.eq("requestId", rid)).first();
                if (req == null) { send(exchange,404,Json.message("Request not found.")); return; }
                if (!"PENDING".equals(req.getString("status"))) { send(exchange,200,Json.message("Request is already " + req.getString("status") + ".")); return; }
                String note = Json.getString(body, "note").trim();
                if (note.isBlank()) note = "Rejected by staff";
                if (note.length() > 300) note = note.substring(0, 300);
                reqs.updateOne(Filters.eq("_id", req.getObjectId("_id")), Updates.combine(
                        Updates.set("status","REJECTED"), Updates.set("resolvedAt", new Date()), Updates.set("resolvedBy", claimUserId(claims)), Updates.set("note", note)));
                int uid = BookDAOImpl.intVal(req, "userId");
                int bookId = BookDAOImpl.intVal(req, "bookId");
                Book b = bookDAO.getBookById(bookId);
                notify(uid, "borrow_rejected", "Your borrow request for \"" + (b==null?("Book #"+bookId):b.getBookName()) + "\" was rejected by librarian/admin.");
                logActivity(claimUserId(claims), "REJECT_BORROW", "Rejected borrow request #" + rid);
                send(exchange,200,Json.message("Borrow request rejected."));
            } else if (path.startsWith("/api/borrow-requests/") && path.endsWith("/cancel") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int rid; try { rid = Integer.parseInt(path.substring("/api/borrow-requests/".length(), path.length()-"/cancel".length())); } catch (NumberFormatException ex) { send(exchange,400,Json.message("Invalid request id.")); return; }
                MongoCollection<Document> reqs = MongoConnect.getInstance().collection(MongoConnect.BORROW_REQUESTS);
                Document req = reqs.find(Filters.eq("requestId", rid)).first();
                if (req == null) { send(exchange,404,Json.message("Request not found.")); return; }
                int uid = BookDAOImpl.intVal(req, "userId");
                if (uid != claimUserId(claims) && !"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden.")); return; }
                if (!"PENDING".equals(req.getString("status"))) { send(exchange,409,Json.message("Request is already " + req.getString("status") + ".")); return; }
                reqs.updateOne(Filters.eq("_id", req.getObjectId("_id")), Updates.combine(Updates.set("status","CANCELLED"), Updates.set("resolvedAt", new Date()), Updates.set("note","Cancelled by member")));
                send(exchange,200,Json.message("Borrow request cancelled."));
            // --- Admin: librarian requests / user management ---
            } else if (path.equals("/api/admin/librarian-requests") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: admin access required.")); return; }
                StringBuilder json = new StringBuilder("["); boolean first=true;
                for (Document d : MongoConnect.getInstance().collection(MongoConnect.USERS).find(Filters.eq("librarianRequestStatus","pending"))) {
                    if(!first) json.append(','); json.append(userJsonDoc(d)); first=false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.startsWith("/api/admin/librarian-requests/") && path.endsWith("/approve") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: admin access required.")); return; }
                int uid = Integer.parseInt(path.substring("/api/admin/librarian-requests/".length(), path.length()-"/approve".length()));
                Document target = MongoConnect.getInstance().collection(MongoConnect.USERS).find(Filters.eq("userId", uid)).first();
                if (target == null) { send(exchange,404,Json.message("User not found.")); return; }
                MongoConnect.getInstance().collection(MongoConnect.USERS).updateOne(Filters.eq("userId", uid),
                        Updates.combine(Updates.set("role","Librarian"), Updates.set("librarianRequestStatus","approved"), Updates.set("updatedAt", new Date())));
                notify(uid, "librarian_request_approved", "Your librarian access request was approved. Please log in again to use librarian features.");
                logActivity(claimUserId(claims), "APPROVE_LIBRARIAN", "Approved librarian request for user #" + uid);
                send(exchange, 200, Json.message("Librarian request approved."));
            } else if (path.startsWith("/api/admin/librarian-requests/") && path.endsWith("/reject") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden: admin access required.")); return; }
                int uid = Integer.parseInt(path.substring("/api/admin/librarian-requests/".length(), path.length()-"/reject".length()));
                MongoConnect.getInstance().collection(MongoConnect.USERS).updateOne(Filters.eq("userId", uid),
                        Updates.combine(Updates.set("librarianRequestStatus","rejected"), Updates.set("updatedAt", new Date())));
                notify(uid, "librarian_request_rejected", "Your librarian access request was rejected by admin. You can continue using the app as a member.");
                logActivity(claimUserId(claims), "REJECT_LIBRARIAN", "Rejected librarian request for user #" + uid);
                send(exchange, 200, Json.message("Librarian request rejected."));
            // --- Notifications ---
            } else if (path.equals("/api/notifications") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int uid = claimUserId(claims);
                MongoCollection<Document> n = MongoConnect.getInstance().collection(MongoConnect.NOTIFICATIONS);
                StringBuilder json = new StringBuilder("["); boolean first=true;
                for (Document d : n.find(Filters.eq("userId", uid)).sort(new Document("notificationId", -1))) {
                    if(!first) json.append(','); json.append(notificationJson(d)); first=false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.startsWith("/api/notifications/") && path.endsWith("/read") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int nid = Integer.parseInt(path.substring("/api/notifications/".length(), path.length()-"/read".length()));
                MongoCollection<Document> n = MongoConnect.getInstance().collection(MongoConnect.NOTIFICATIONS);
                n.updateOne(Filters.and(Filters.eq("notificationId", nid), Filters.eq("userId", claimUserId(claims))), Updates.set("read", true));
                send(exchange, 200, Json.message("Notification marked as read."));
            // --- Issue reports: any logged-in user submits; only Admin lists them ---
            } else if (path.equals("/api/issues") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int me = claimUserId(claims);
                String description = Json.getString(body, "description");
                if (description == null || description.isBlank()) { send(exchange, 400, Json.message("Please describe the issue.")); return; }
                description = description.trim();
                if (description.length() > 2000) description = description.substring(0, 2000);
                String log = Json.getString(body, "log");
                if (log == null) log = "";
                if (log.length() > 20000) log = log.substring(0, 20000);
                Document sender = findUserDoc(me);
                String userName = Json.getString(body, "userName");
                if (userName == null || userName.isBlank()) {
                    userName = sender != null && sender.getString("userName") != null ? sender.getString("userName") : "User";
                }
                String role = claims.get("role") != null ? claims.get("role") : (sender != null ? sender.getString("role") : "User");
                MongoCollection<Document> reports = MongoConnect.getInstance().collection(MongoConnect.ISSUE_REPORTS);
                int rid = MongoConnect.getInstance().nextId(MongoConnect.ISSUE_REPORTS, "reportId");
                reports.insertOne(new Document()
                        .append("reportId", rid)
                        .append("userId", me)
                        .append("userName", userName.trim())
                        .append("role", role)
                        .append("description", description)
                        .append("log", log)
                        .append("createdAt", new Date()));
                for (Document a : MongoConnect.getInstance().collection(MongoConnect.USERS).find(Filters.eq("role", "Admin"))) {
                    notify(BookDAOImpl.intVal(a, "userId"), "issue_report",
                            "Issue reported by " + userName.trim() + ": " + (description.length() > 80 ? description.substring(0, 80) + "..." : description));
                }
                logActivity(me, "ISSUE_REPORT", "Submitted issue report #" + rid);
                send(exchange, 200, "{\"reportId\":" + rid + ",\"message\":" + Json.quote("Issue report submitted. Thank you — an admin will review it.") + "}");
            } else if (path.equals("/api/issues") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                if (!"Admin".equalsIgnoreCase(claims.get("role"))) { send(exchange, 403, Json.message("Forbidden: admin access required.")); return; }
                MongoCollection<Document> reports = MongoConnect.getInstance().collection(MongoConnect.ISSUE_REPORTS);
                StringBuilder json = new StringBuilder("["); boolean first = true;
                for (Document d : reports.find().sort(new Document("reportId", -1))) {
                    if (!first) json.append(',');
                    json.append(issueJson(d));
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            // --- Chat: admin<->librarian/member, librarian<->librarian/member/admin, member<->librarian/admin. ---
            } else if (path.equals("/api/chat/contacts") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int me = claimUserId(claims);
                boolean callerAdmin = "Admin".equalsIgnoreCase(claims.get("role"));
                boolean callerLibrarian = "Librarian".equalsIgnoreCase(claims.get("role"));
                StringBuilder json = new StringBuilder("["); boolean first = true;
                for (Document d : MongoConnect.getInstance().collection(MongoConnect.USERS).find()) {
                    int uid = BookDAOImpl.intVal(d, "userId");
                    if (uid == me) continue;
                    String r = d.getString("role"); if (r == null) r = "User";
                    boolean isAdmin = "Admin".equalsIgnoreCase(r);
                    boolean isLibrarian = "Librarian".equalsIgnoreCase(r);
                    boolean allowed = callerAdmin ? (isLibrarian || !isAdmin) : (callerLibrarian ? true : (isLibrarian || isAdmin));
                    // members cannot chat with other members
                    if (!callerAdmin && !callerLibrarian && !isLibrarian && !isAdmin) allowed = false;
                    // no admin-admin chat
                    if (callerAdmin && isAdmin) allowed = false;
                    if (!allowed) continue;
                    if (!first) json.append(',');
                    json.append(userJsonDoc(d));
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.equals("/api/chat/conversations") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int me = claimUserId(claims);
                MongoCollection<Document> msgs = MongoConnect.getInstance().collection(MongoConnect.CHAT_MESSAGES);
                Map<Integer, Document> lastByPeer = new LinkedHashMap<>();
                Map<Integer, Integer> unreadByPeer = new HashMap<>();
                for (Document d : msgs.find(Filters.or(Filters.eq("senderId", me), Filters.eq("receiverId", me))).sort(new Document("createdAt", -1))) {
                    int peer = BookDAOImpl.intVal(d, "senderId") == me
                            ? BookDAOImpl.intVal(d, "receiverId") : BookDAOImpl.intVal(d, "senderId");
                    lastByPeer.putIfAbsent(peer, d);
                    if (BookDAOImpl.intVal(d, "receiverId") == me && !Boolean.TRUE.equals(d.getBoolean("read"))) {
                        unreadByPeer.merge(peer, 1, Integer::sum);
                    }
                }
                StringBuilder json = new StringBuilder("["); boolean first = true;
                for (Map.Entry<Integer, Document> e : lastByPeer.entrySet()) {
                    if (!first) json.append(',');
                    json.append("{\"peerId\":").append(e.getKey())
                            .append(",\"unread\":").append(unreadByPeer.getOrDefault(e.getKey(), 0))
                            .append(",\"lastAt\":").append(Json.quote(iso(e.getValue().getDate("createdAt"))))
                            .append(",\"lastMessage\":").append(chatJson(e.getValue())).append("}");
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.equals("/api/chat/messages") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int me = claimUserId(claims);
                int peerId;
                try { peerId = Integer.parseInt(queryParam(exchange, "peerId")); } catch (Exception ex) { peerId = 0; }
                Document peer = findUserDoc(peerId);
                if (!canChat(me, claims.get("role"), peer)) { send(exchange, 403, Json.message("Forbidden: you cannot chat with this user.")); return; }
                MongoCollection<Document> msgs = MongoConnect.getInstance().collection(MongoConnect.CHAT_MESSAGES);
                msgs.updateMany(
                        Filters.and(Filters.eq("senderId", peerId), Filters.eq("receiverId", me), Filters.eq("read", false)),
                        Updates.set("read", true));
                Iterable<Document> docs = msgs.find(Filters.or(
                        Filters.and(Filters.eq("senderId", me), Filters.eq("receiverId", peerId)),
                        Filters.and(Filters.eq("senderId", peerId), Filters.eq("receiverId", me))))
                        .sort(new Document("createdAt", 1));
                StringBuilder json = new StringBuilder("["); boolean first = true;
                for (Document d : docs) {
                    if (!first) json.append(',');
                    json.append(chatJson(d));
                    first = false;
                }
                send(exchange, 200, json.append(']').toString());
            } else if (path.equals("/api/chat/messages") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int me = claimUserId(claims);
                int receiverId = Json.getInt(body, "receiverId", 0);
                String text = Json.getString(body, "body");
                if (text == null || text.isBlank()) { send(exchange, 400, Json.message("Message cannot be empty.")); return; }
                text = text.trim();
                if (text.length() > 1000) { send(exchange, 400, Json.message("Message is too long (max 1000 characters).")); return; }
                Document peer = findUserDoc(receiverId);
                if (!canChat(me, claims.get("role"), peer)) { send(exchange, 403, Json.message("Forbidden: you cannot chat with this user.")); return; }
                Document sender = findUserDoc(me);
                String senderName = sender != null && sender.getString("userName") != null ? sender.getString("userName") : "User";
                String receiverName = peer.getString("userName") != null ? peer.getString("userName") : "User";
                MongoCollection<Document> msgs = MongoConnect.getInstance().collection(MongoConnect.CHAT_MESSAGES);
                int mid = MongoConnect.getInstance().nextId(MongoConnect.CHAT_MESSAGES, "messageId");
                Document doc = new Document()
                        .append("messageId", mid)
                        .append("senderId", me)
                        .append("receiverId", receiverId)
                        .append("senderName", senderName)
                        .append("receiverName", receiverName)
                        .append("body", text)
                        .append("read", false)
                        .append("createdAt", new Date());
                msgs.insertOne(doc);
                notify(receiverId, "chat", "New message from " + senderName + ": " + (text.length() > 80 ? text.substring(0, 80) + "..." : text));
                logActivity(me, "CHAT_MESSAGE", "Sent a chat message to user #" + receiverId);
                send(exchange, 200, chatJson(doc));
            // --- Reservations ---
            } else if (path.equals("/api/reservations") && method.equals("POST")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int uid = claimUserId(claims);
                int bookId = Json.getInt(body, "bookId", 0);
                Book b = bookDAO.getBookById(bookId);
                if (b == null) { send(exchange, 404, Json.message("Book not found.")); return; }
                if (b.getTotalBook() > 0) { send(exchange, 200, Json.message("Book is currently available. You can borrow it now.")); return; }
                MongoCollection<Document> r = MongoConnect.getInstance().collection(MongoConnect.RESERVATIONS);
                Document existing = r.find(Filters.and(Filters.eq("userId", uid), Filters.eq("bookId", bookId), Filters.eq("status", "ACTIVE"))).first();
                if (existing != null) { send(exchange, 200, Json.message("You already have an active reservation for this book.")); return; }
                long pos = r.countDocuments(Filters.and(Filters.eq("bookId", bookId), Filters.eq("status", "ACTIVE"))) + 1;
                int rid = MongoConnect.getInstance().nextId(MongoConnect.RESERVATIONS, "reservationId");
                r.insertOne(new Document().append("reservationId", rid).append("userId", uid).append("bookId", bookId)
                        .append("status", "ACTIVE").append("queuePosition", (int)pos).append("createdAt", new Date()));
                logActivity(uid, "RESERVE", "Reserved book #" + bookId);
                notify(uid, "reservation", "Reservation placed for \"" + b.getBookName() + "\". Queue position: " + pos + ".");
                send(exchange, 200, "{\"reservationId\":" + rid + ",\"message\":" + Json.quote("Reservation placed. Queue position: " + pos) + "}");
            } else if (path.equals("/api/reservations") && method.equals("GET")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                boolean isLib = "Librarian".equalsIgnoreCase(claims.get("role")) || "Admin".equalsIgnoreCase(claims.get("role"));
                MongoCollection<Document> r = MongoConnect.getInstance().collection(MongoConnect.RESERVATIONS);
                Iterable<Document> docs = isLib ? r.find().sort(new Document("reservationId",-1)) : r.find(Filters.eq("userId", claimUserId(claims))).sort(new Document("reservationId",-1));
                StringBuilder json = new StringBuilder("["); boolean first=true;
                for (Document d : docs) { if(!first) json.append(','); json.append(reservationJson(d)); first=false; }
                send(exchange, 200, json.append(']').toString());
            } else if (path.startsWith("/api/reservations/") && method.equals("DELETE")) {
                Map<String,String> claims = requireAuth(exchange); if (claims == null) return;
                int rid = Integer.parseInt(path.substring("/api/reservations/".length()));
                MongoCollection<Document> r = MongoConnect.getInstance().collection(MongoConnect.RESERVATIONS);
                Document res = r.find(Filters.eq("reservationId", rid)).first();
                if (res == null) { send(exchange, 404, Json.message("Reservation not found.")); return; }
                int owner = BookDAOImpl.intVal(res, "userId");
                if (owner != claimUserId(claims) && !"Librarian".equalsIgnoreCase(claims.get("role"))) { send(exchange,403,Json.message("Forbidden.")); return; }
                r.updateOne(Filters.eq("reservationId", rid), Updates.set("status", "CANCELLED"));
                logActivity(claimUserId(claims), "RESERVATION_CANCEL", "Cancelled reservation #" + rid);
                send(exchange, 200, Json.message("Reservation cancelled."));
            } else {
                send(exchange, 404, Json.message("Not found: " + method + " " + path));
            }
        } catch (Exception e) {
            e.printStackTrace();
            try {
                send(exchange, 500, Json.message("Error: " + e.getMessage()));
            } catch (Exception ignored) {
                // connection already broken
            }
        } finally {
            exchange.close();
        }
    }

    // --- serialization helpers -------------------------------------------------

    private static String bookJson(Book b) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"bookId\":").append(b.getBookId())
                .append(",\"bookName\":").append(Json.quote(b.getBookName()))
                .append(",\"author\":").append(Json.quote(b.getAuthor()))
                .append(",\"available\":").append(b.getAvailable())
                .append(",\"totalBook\":").append(b.getTotalBook())
                .append(",\"publisherId\":").append(b.getPublizerId())
                .append(",\"amount\":").append(b.getAmount())
                .append(",\"domainId\":").append(b.getDomainId())
                .append(",\"shelfNo\":").append(b.getShelfNo())
                .append(",\"isbn\":").append(b.getIsbn() == null ? "null" : Json.quote(b.getIsbn()))
                .append(",\"description\":").append(b.getDescription() == null ? "null" : Json.quote(b.getDescription()))
                .append(",\"coverImage\":").append(b.getCoverImage() == null ? "null" : Json.quote(b.getCoverImage()))
                .append(",\"category\":").append(b.getCategory() == null ? "null" : Json.quote(b.getCategory()))
                .append(",\"language\":").append(b.getLanguage() == null ? "null" : Json.quote(b.getLanguage()))
                .append(",\"publicationYear\":").append(b.getPublicationYear() == null ? "null" : b.getPublicationYear())
                .append("}");
        return sb.toString();
    }

    private static String roleOf(User u) {
        return (u instanceof Admin) ? "Admin" : (u instanceof Librarian) ? "Librarian" : "User";
    }

    private static String userJson(User u) {
        return "{\"userId\":" + u.getUserId()
                + ",\"userName\":" + Json.quote(u.getUserName())
                + ",\"email\":" + Json.quote(u.getEmail())
                + ",\"role\":" + Json.quote(roleOf(u)) + "}";
    }

    private static String userJsonDoc(Document d) {
        String role = d.getString("role");
        if (role == null) role = "User";
        String req = d.getString("librarianRequestStatus");
        if (req == null) req = "none";
        String status = d.getString("accountStatus");
        if (status == null) status = "active";
        String img = d.getString("profileImage");
        return "{\"userId\":" + BookDAOImpl.intVal(d, "userId")
                + ",\"userName\":" + Json.quote(String.valueOf(d.getString("userName")))
                + ",\"email\":" + Json.quote(String.valueOf(d.getString("email")))
                + ",\"role\":" + Json.quote(role)
                + ",\"librarianRequestStatus\":" + Json.quote(req)
                + ",\"accountStatus\":" + Json.quote(status)
                + ",\"profileImage\":" + (img == null ? "null" : Json.quote(img)) + "}";
    }

    private static String borrowingJson(Document d) {
        return "{\"transactionId\":" + BookDAOImpl.intVal(d, "transactionId")
                + ",\"userId\":" + BookDAOImpl.intVal(d, "userId")
                + ",\"bookId\":" + BookDAOImpl.intVal(d, "bookId")
                + ",\"issueDate\":" + Json.quote(iso(d.getDate("issuedDate")))
                + ",\"dueDate\":" + Json.quote(iso(d.getDate("returnDate")))
                + ",\"actualReturnDate\":" + (d.getDate("actualReturnDate") == null
                        ? "null" : Json.quote(iso(d.getDate("actualReturnDate"))))
                + ",\"isReturned\":" + Boolean.TRUE.equals(d.getBoolean("isReturned"))
                + ",\"feesAmount\":" + BookDAOImpl.intVal(d, "feesAmount")
                + ",\"isPaid\":" + Boolean.TRUE.equals(d.getBoolean("isPaid")) + "}";
    }

    private static String iso(Date d) {
        return d == null ? "" : d.toInstant().toString();
    }

    private static String validateBookBody(Map<String, Object> body) {
        String name = Json.getString(body, "bookName").trim();
        String author = Json.getString(body, "author").trim();
        int total = Json.getInt(body, "totalBook", -1);
        int amount = Json.getInt(body, "amount", -1);
        int shelf = Json.getInt(body, "shelfNo", -1);
        int publisher = Json.getInt(body, "publisherId", Json.getInt(body, "publizerId", -1));
        int domain = Json.getInt(body, "domainId", -1);
        if (name.isBlank() || name.length() > 200) return "Book name is required.";
        if (author.isBlank() || author.length() > 120) return "Author is required.";
        if (total < 0 || total > 100000) return "Total copies must be 0 or more.";
        if (amount < 0 || amount > 1000000) return "Amount must be 0 or more.";
        if (shelf < 0 || shelf > 100000) return "Shelf number must be 0 or more.";
        if (publisher < 0) return "Publisher id is invalid.";
        if (domain < 0) return "Domain id is invalid.";
        String isbn = Json.getString(body, "isbn").trim();
        if (isbn.length() > 40) return "ISBN is too long.";
        return null;
    }

    private static Book bookFromBody(Map<String, Object> body, int id) {
        int total = Json.getInt(body, "totalBook", 0);
        Book book = new Book(id,
                Json.getString(body, "bookName"),
                Json.getString(body, "author"),
                Json.getBool(body, "available", total > 0),
                total,
                Json.getInt(body, "publisherId", Json.getInt(body, "publizerId", 0)),
                Json.getInt(body, "amount", 0),
                Json.getInt(body, "domainId", 0),
                Json.getInt(body, "shelfNo", 0));
        String isbn = Json.getString(body, "isbn");
        String description = Json.getString(body, "description");
        String coverImage = Json.getString(body, "coverImage");
        String category = Json.getString(body, "category");
        String language = Json.getString(body, "language");
        Object year = body.get("publicationYear");
        if (!isbn.isBlank()) book.setIsbn(isbn);
        if (!description.isBlank()) book.setDescription(description);
        if (!coverImage.isBlank()) book.setCoverImage(coverImage);
        if (!category.isBlank()) book.setCategory(category);
        if (!language.isBlank()) book.setLanguage(language);
        if (year instanceof Number) book.setPublicationYear(((Number) year).intValue());
        return book;
    }

    private static final long REQUEST_TTL_MS = 24L * 60 * 60 * 1000;

    private static String borrowRequestJson(Document d) {
        return "{\"requestId\":" + BookDAOImpl.intVal(d, "requestId")
                + ",\"userId\":" + BookDAOImpl.intVal(d, "userId")
                + ",\"bookId\":" + BookDAOImpl.intVal(d, "bookId")
                + ",\"status\":" + Json.quote(String.valueOf(d.getString("status")))
                + ",\"requestedAt\":" + Json.quote(iso(d.getDate("requestedAt")))
                + ",\"expiresAt\":" + Json.quote(iso(d.getDate("expiresAt")))
                + ",\"resolvedAt\":" + (d.getDate("resolvedAt")==null?"null":Json.quote(iso(d.getDate("resolvedAt"))))
                + ",\"resolvedBy\":" + BookDAOImpl.intVal(d, "resolvedBy")
                + ",\"note\":" + Json.quote(String.valueOf(d.getString("note") == null ? "" : d.getString("note"))) + "}";
    }

    private void notifyStaff(String type, String message) {
        for (Document u : MongoConnect.getInstance().collection(MongoConnect.USERS)
                .find(Filters.in("role", java.util.Arrays.asList("Admin", "Librarian")))) {
            notify(BookDAOImpl.intVal(u, "userId"), type, message);
        }
    }

    private void expireBorrowRequests() {
        try {
            MongoCollection<Document> reqs = MongoConnect.getInstance().collection(MongoConnect.BORROW_REQUESTS);
            Date now = new Date();
            for (Document d : reqs.find(Filters.and(Filters.eq("status","PENDING"), Filters.lt("expiresAt", now)))) {
                reqs.updateOne(Filters.eq("_id", d.getObjectId("_id")), Updates.combine(
                        Updates.set("status","EXPIRED"), Updates.set("resolvedAt", now), Updates.set("note","Auto-expired after 24 hours")));
                int uid = BookDAOImpl.intVal(d, "userId");
                int bookId = BookDAOImpl.intVal(d, "bookId");
                Book b = bookDAO.getBookById(bookId);
                notify(uid, "borrow_request_expired", "Your borrow request for \"" + (b==null?("Book #"+bookId):b.getBookName()) + "\" expired after 24 hours with no admin/librarian action.");
                notifyStaff("borrow_request_expired", "Borrow request #" + BookDAOImpl.intVal(d,"requestId") + " expired (no action within 24 hours).");
            }
        } catch (Exception ignored) {}
    }

    private void runReminders() {
        try {
            Date now = new Date();
            long dayMs = 24L*60*60*1000;
            MongoCollection<Document> bor = MongoConnect.getInstance().collection(MongoConnect.BORROWED_BOOKS);
            for (Document d : bor.find(Filters.eq("isReturned", false))) {
                Date due = d.getDate("returnDate");
                if (due == null) continue;
                long diff = due.getTime() - now.getTime();
                int uid = BookDAOImpl.intVal(d, "userId");
                int bookId = BookDAOImpl.intVal(d, "bookId");
                Book b = bookDAO.getBookById(bookId);
                String bname = b==null?("Book #"+bookId):b.getBookName();
                if (diff > 0 && diff <= dayMs) {
                    String key = "due_soon_" + BookDAOImpl.intVal(d,"transactionId") + "_" + new java.text.SimpleDateFormat("yyyy-MM-dd").format(now);
                    if (!notificationExists(uid, key)) notify(uid, "due_soon", "Reminder: \"" + bname + "\" is due in 1 day. Please return it on time to avoid fees.", key);
                } else if (diff < 0) {
                    String key = "overdue_" + BookDAOImpl.intVal(d,"transactionId") + "_" + new java.text.SimpleDateFormat("yyyy-MM-dd").format(now);
                    int days = (int)Math.ceil((-diff) / (double)dayMs);
                    if (!notificationExists(uid, key)) notify(uid, "overdue", "Overdue: \"" + bname + "\" is " + days + " day(s) late. Late fee is ₹1/day. Please return and pay the fee.", key);
                }
            }
            // payment delay: returned but unpaid
            for (Document d : bor.find(Filters.and(Filters.eq("isReturned", true), Filters.eq("isPaid", false), Filters.gt("feesAmount", 0)))) {
                int uid = BookDAOImpl.intVal(d, "userId");
                int bookId = BookDAOImpl.intVal(d, "bookId");
                Book b = bookDAO.getBookById(bookId);
                String bname = b==null?("Book #"+bookId):b.getBookName();
                String key = "fee_due_" + BookDAOImpl.intVal(d,"transactionId") + "_" + new java.text.SimpleDateFormat("yyyy-MM-dd").format(now);
                if (!notificationExists(uid, key)) notify(uid, "payment_delay", "Payment pending: ₹" + BookDAOImpl.intVal(d,"feesAmount") + " for \"" + bname + "\". Please pay to restore borrowing access.", key);
            }
        } catch (Exception ignored) {}
    }

    private boolean notificationExists(int userId, String dedupeKey) {
        MongoCollection<Document> n = MongoConnect.getInstance().collection(MongoConnect.NOTIFICATIONS);
        return n.find(Filters.and(Filters.eq("userId", userId), Filters.eq("dedupeKey", dedupeKey))).first() != null;
    }

    private void notify(int userId, String type, String message, String dedupeKey) {
        try {
            MongoCollection<Document> n = MongoConnect.getInstance().collection(MongoConnect.NOTIFICATIONS);
            if (dedupeKey != null && notificationExists(userId, dedupeKey)) return;
            Document doc = new Document()
                    .append("notificationId", MongoConnect.getInstance().nextId(MongoConnect.NOTIFICATIONS, "notificationId"))
                    .append("userId", userId)
                    .append("type", type)
                    .append("message", message)
                    .append("read", false)
                    .append("createdAt", new Date());
            if (dedupeKey != null) doc.append("dedupeKey", dedupeKey);
            n.insertOne(doc);
        } catch (Exception ignored) {}
    }

    // --- notifications / activity / reservations -------------------------------

    private void logActivity(int userId, String action, String detail) {
        try {
            MongoCollection<Document> logs = MongoConnect.getInstance().collection(MongoConnect.ACTIVITY_LOGS);
            logs.insertOne(new Document()
                    .append("logId", MongoConnect.getInstance().nextId(MongoConnect.ACTIVITY_LOGS, "logId"))
                    .append("userId", userId)
                    .append("action", action)
                    .append("detail", detail)
                    .append("createdAt", new Date()));
        } catch (Exception ignored) {}
    }

    private void notify(int userId, String type, String message) {
        try {
            MongoCollection<Document> n = MongoConnect.getInstance().collection(MongoConnect.NOTIFICATIONS);
            n.insertOne(new Document()
                    .append("notificationId", MongoConnect.getInstance().nextId(MongoConnect.NOTIFICATIONS, "notificationId"))
                    .append("userId", userId)
                    .append("type", type)
                    .append("message", message)
                    .append("read", false)
                    .append("createdAt", new Date()));
        } catch (Exception ignored) {}
    }

    private static String reservationJson(Document d) {
        return "{\"reservationId\":" + BookDAOImpl.intVal(d, "reservationId")
                + ",\"userId\":" + BookDAOImpl.intVal(d, "userId")
                + ",\"bookId\":" + BookDAOImpl.intVal(d, "bookId")
                + ",\"status\":" + Json.quote(String.valueOf(d.getString("status")))
                + ",\"queuePosition\":" + BookDAOImpl.intVal(d, "queuePosition")
                + ",\"createdAt\":" + Json.quote(iso(d.getDate("createdAt"))) + "}";
    }

    private static String notificationJson(Document d) {
        return "{\"notificationId\":" + BookDAOImpl.intVal(d, "notificationId")
                + ",\"userId\":" + BookDAOImpl.intVal(d, "userId")
                + ",\"type\":" + Json.quote(String.valueOf(d.getString("type")))
                + ",\"message\":" + Json.quote(String.valueOf(d.getString("message")))
                + ",\"read\":" + Boolean.TRUE.equals(d.getBoolean("read"))
                + ",\"createdAt\":" + Json.quote(iso(d.getDate("createdAt"))) + "}";
    }

    // --- chat helpers ------------------------------------------------------------

    private static boolean isStaffRole(String role) {
        return "Librarian".equalsIgnoreCase(role) || "Admin".equalsIgnoreCase(role);
    }

    private static Document findUserDoc(int userId) {
        if (userId <= 0) return null;
        return MongoConnect.getInstance().collection(MongoConnect.USERS)
                .find(Filters.eq("userId", userId)).first();
    }

    /**
     * Chat pairs: Admin<->Librarian/Member, Librarian<->Admin/Librarian/Member, Member<->Admin/Librarian.
     * Admin-admin and member-member chat is not allowed. Nobody chats with themselves.
     */
    private static boolean canChat(int me, String myRole, Document peer) {
        if (peer == null) return false;
        int peerId = BookDAOImpl.intVal(peer, "userId");
        if (peerId == me || peerId <= 0) return false;
        String peerRole = peer.getString("role");
        boolean meAdmin = "Admin".equalsIgnoreCase(myRole);
        boolean peerAdmin = "Admin".equalsIgnoreCase(peerRole);
        boolean meLibrarian = "Librarian".equalsIgnoreCase(myRole);
        boolean peerLibrarian = "Librarian".equalsIgnoreCase(peerRole);
        boolean meMember = !meAdmin && !meLibrarian;
        boolean peerMember = !peerAdmin && !peerLibrarian;
        if (meAdmin && peerAdmin) return false;
        if (meMember && peerMember) return false;
        return (meAdmin && (peerLibrarian || peerMember))
                || (meLibrarian && (peerAdmin || peerLibrarian || peerMember))
                || (meMember && (peerAdmin || peerLibrarian));
    }

    private static String issueJson(Document d) {
        return "{\"reportId\":" + BookDAOImpl.intVal(d, "reportId")
                + ",\"userId\":" + BookDAOImpl.intVal(d, "userId")
                + ",\"userName\":" + Json.quote(d.getString("userName") == null ? "" : d.getString("userName"))
                + ",\"role\":" + Json.quote(d.getString("role") == null ? "" : d.getString("role"))
                + ",\"description\":" + Json.quote(d.getString("description") == null ? "" : d.getString("description"))
                + ",\"log\":" + Json.quote(d.getString("log") == null ? "" : d.getString("log"))
                + ",\"createdAt\":" + Json.quote(iso(d.getDate("createdAt"))) + "}";
    }

    private static String chatJson(Document d) {
        return "{\"messageId\":" + BookDAOImpl.intVal(d, "messageId")
                + ",\"senderId\":" + BookDAOImpl.intVal(d, "senderId")
                + ",\"receiverId\":" + BookDAOImpl.intVal(d, "receiverId")
                + ",\"senderName\":" + Json.quote(d.getString("senderName") == null ? "" : d.getString("senderName"))
                + ",\"receiverName\":" + Json.quote(d.getString("receiverName") == null ? "" : d.getString("receiverName"))
                + ",\"body\":" + Json.quote(d.getString("body") == null ? "" : d.getString("body"))
                + ",\"read\":" + Boolean.TRUE.equals(d.getBoolean("read"))
                + ",\"createdAt\":" + Json.quote(iso(d.getDate("createdAt"))) + "}";
    }

    // --- HTTP helpers ------------------------------------------------------------

    private static void cors(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-User-Id");
        // Cache preflight results in browsers for 10 minutes to avoid an extra
        // OPTIONS round-trip before authenticated GET/POST requests.
        exchange.getResponseHeaders().set("Access-Control-Max-Age", "600");
    }

    private static String bearer(HttpExchange exchange) {
        String h = exchange.getRequestHeaders().getFirst("Authorization");
        if (h == null) return null;
        if (h.toLowerCase().startsWith("bearer ")) return h.substring(7).trim();
        return null;
    }

    private static java.util.Map<String,String> requireAuth(HttpExchange exchange) throws IOException {
        java.util.Map<String,String> claims = SecurityUtil.verifyToken(bearer(exchange));
        if (claims == null) { send(exchange, 401, Json.message("Authentication required. Please log in.")); return null; }
        return claims;
    }

    private static boolean requireRole(HttpExchange exchange, java.util.Map<String,String> claims, String role) throws IOException {
        if (claims == null) return false;
        if (!role.equalsIgnoreCase(claims.get("role"))) { send(exchange, 403, Json.message("Forbidden: " + role + " access required.")); return false; }
        return true;
    }

    private static int claimUserId(java.util.Map<String,String> claims) {
        try { return Integer.parseInt(claims.getOrDefault("uid","0")); } catch (Exception e) { return 0; }
    }

    private static void send(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }

    private static Map<String, Object> readBody(HttpExchange exchange) throws IOException {
        String text = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return Json.parseObject(text);
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return "";
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }
}

