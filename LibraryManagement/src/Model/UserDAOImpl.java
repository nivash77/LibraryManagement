package Model;

import DBConnection.MongoConnect;
import api.SecurityUtil;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** MongoDB implementation of UserDAO (collections: users, books for shelf lookup). */
public class UserDAOImpl implements UserDAO {
    private final MongoCollection<Document> users;
    private final MongoCollection<Document> books;

    public UserDAOImpl() {
        MongoConnect db = MongoConnect.getInstance();
        this.users = db.collection(MongoConnect.USERS);
        this.books = db.collection(MongoConnect.BOOKS);
    }

    private static User toUser(Document doc) {
        int userId = BookDAOImpl.intVal(doc, "userId");
        String userName = doc.getString("userName");
        String email = doc.getString("email");
        String role = doc.getString("role");
        if ("Admin".equalsIgnoreCase(role)) {
            return new Admin(userId, userName, email);
        }
        if ("Librarian".equalsIgnoreCase(role)) {
            return new Librarian(userId, userName, email);
        }
        return new NormalUser(userId, userName, email);
    }

    @Override
    public User loginUser(String email, String password) {
        Document doc = users.find(Filters.eq("email", email)).first();
        if (doc == null) return null;
        String stored = doc.getString("password_hash");
        if (!SecurityUtil.verifyPassword(password, stored)) return null;
        // Transparent migration: upgrade legacy plain-text password on successful login.
        if (SecurityUtil.isLegacyPassword(stored)) {
            users.updateOne(Filters.eq("_id", doc.get("_id")),
                    Updates.combine(Updates.set("password_hash", SecurityUtil.hashPassword(password)),
                            Updates.set("updatedAt", new Date())));
        }
        // Account status gate (default active).
        String status = doc.getString("accountStatus");
        if (status != null && status.equalsIgnoreCase("inactive")) return null;
        return toUser(doc);
    }

    @Override
    public String addUser(User user, String password) {
        int newId = MongoConnect.getInstance().nextId(MongoConnect.USERS, "userId");
        users.insertOne(new Document()
                .append("userId", newId)
                .append("userName", user.getUserName())
                .append("email", user.getEmail())
                .append("password_hash", SecurityUtil.hashPassword(password))
                .append("role", user.getRole())
                .append("librarianRequestStatus", "none")
                .append("accountStatus", "active")
                .append("createdAt", new Date())
                .append("updatedAt", new Date()));
        return "User added successfully.";
    }

    @Override
    public int registerUser(User user, String password) {
        if (doesUserExistByEmail(user.getEmail())) {
            return -2;
        }
        try {
            addUser(user, password);
        } catch (Exception e) {
            e.printStackTrace();
            return -1;
        }
        Document doc = users.find(Filters.eq("email", user.getEmail())).first();
        return doc == null ? -1 : BookDAOImpl.intVal(doc, "userId");
    }

    @Override
    public int getSelfNoByBookName(String bookName) {
        Document doc = books.find(Filters.eq("bookName", bookName)).first();
        if (doc == null) {
            return -1;
        }
        int shelfNo = BookDAOImpl.intVal(doc, "shelfNo");
        return shelfNo > 0 ? shelfNo : -1;
    }

    @Override
    public String ChangePassword(String email, String oldpassword, String newpassword) {
        Document doc = users.find(Filters.eq("email", email)).first();
        if (doc == null) {
            return "User does Not Exists";
        }
        String stored = doc.getString("password_hash");
        if (SecurityUtil.verifyPassword(oldpassword, stored)) {
            users.updateOne(Filters.eq("email", email),
                    Updates.combine(Updates.set("password_hash", SecurityUtil.hashPassword(newpassword)),
                            Updates.set("updatedAt", new Date())));
            return "Password change successfully";
        }
        return "password is not match";
    }

    @Override
    public boolean CheckPassword(String email, String password) {
        Document doc = users.find(Filters.eq("email", email)).projection(new Document("password_hash", 1)).first();
        return doc != null && SecurityUtil.verifyPassword(password, doc.getString("password_hash"));
    }

    private boolean doesUserExistByEmail(String email) {
        return users.find(Filters.eq("email", email)).first() != null;
    }

    @Override
    public User getUserById(int userId) {
        Document doc = users.find(Filters.eq("userId", userId)).first();
        return doc == null ? null : toUser(doc);
    }

    @Override
    public boolean doesUserExist(int userId) {
        return users.find(Filters.eq("userId", userId)).first() != null;
    }

    @Override
    public List<User> getAllUsers() throws Exception {
        List<User> result = new ArrayList<>();
        for (Document doc : users.find()) {
            result.add(toUser(doc));
        }
        return result;
    }
}
