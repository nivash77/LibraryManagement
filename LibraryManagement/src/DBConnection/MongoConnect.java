package DBConnection;

import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
import org.bson.Document;

/**
 * MongoDB connection singleton — replaces the old JDBC DBConnect.
 * Collection names mirror the old MySQL tables:
 *   Books -> books, Users -> users, BorrowedBooks -> borrowed_books
 * The connection URL/database come from DbConfig (.env file).
 */
public class MongoConnect {
    public static final String BOOKS = "books";
    public static final String USERS = "users";
    public static final String BORROWED_BOOKS = "borrowed_books";
    public static final String BORROW_REQUESTS = "borrow_requests";
    public static final String RESERVATIONS = "reservations";
    public static final String NOTIFICATIONS = "notifications";
    public static final String ACTIVITY_LOGS = "activity_logs";
    public static final String CHAT_MESSAGES = "chat_messages";
    public static final String ISSUE_REPORTS = "issue_reports";

    private static MongoConnect instance;
    private final MongoClient client;
    private final MongoDatabase database;

    private MongoConnect() {
        DbConfig config = new DbConfig();
        client = MongoClients.create(config.getMongoUri());
        database = client.getDatabase(config.getDbName());
        try {
            database.runCommand(new Document("ping", 1));
            System.out.println("MongoDB Connected Successfully! database=" + config.getDbName());
        } catch (MongoException e) {
            System.out.println("MongoDB Connection Error: " + e.getMessage());
        }
        createIndexes();
    }

    private void createIndexes() {
        try {
            collection(USERS).createIndex(Indexes.ascending("email"),
                    new IndexOptions().unique(true));
            collection(BOOKS).createIndex(Indexes.ascending("bookId"),
                    new IndexOptions().unique(true));
            collection(BORROWED_BOOKS).createIndex(Indexes.ascending("transactionId"),
                    new IndexOptions().unique(true));
            collection(BORROW_REQUESTS).createIndex(Indexes.ascending("requestId"),
                    new IndexOptions().unique(true));
            collection(RESERVATIONS).createIndex(Indexes.ascending("reservationId"),
                    new IndexOptions().unique(true));
            collection(NOTIFICATIONS).createIndex(Indexes.ascending("notificationId"),
                    new IndexOptions().unique(true));
            collection(ACTIVITY_LOGS).createIndex(Indexes.ascending("logId"),
                    new IndexOptions().unique(true));
            collection(CHAT_MESSAGES).createIndex(Indexes.ascending("messageId"),
                    new IndexOptions().unique(true));
            collection(ISSUE_REPORTS).createIndex(Indexes.ascending("reportId"),
                    new IndexOptions().unique(true));
        } catch (MongoException e) {
            System.out.println("Index creation warning: " + e.getMessage());
        }
    }

    public static MongoConnect getInstance() {
        if (instance == null) {
            instance = new MongoConnect();
        }
        return instance;
    }

    public MongoDatabase getDatabase() {
        return database;
    }

    public MongoCollection<Document> collection(String name) {
        return database.getCollection(name);
    }

    /**
     * Next numeric id for a collection field (replaces MySQL AUTO_INCREMENT).
     * Uses an atomic counter document so concurrent requests never get the same id.
     */
    public int nextId(String collectionName, String field) {
        MongoCollection<Document> counters = collection("counters");
        String key = collectionName + "_" + field;
        Document counter = counters.find(Filters.eq("_id", key)).first();
        if (counter == null) {
            // Seed from the current max so existing data keeps working.
            Document top = collection(collectionName).find().sort(new Document(field, -1)).limit(1).first();
            int max = 0;
            if (top != null && top.get(field) instanceof Number) {
                max = ((Number) top.get(field)).intValue();
            }
            try {
                counters.insertOne(new Document("_id", key).append("seq", max));
            } catch (MongoException ignored) {
                // another thread/request seeded it first — safe to continue
            }
        }
        Document updated = counters.findOneAndUpdate(
                Filters.eq("_id", key),
                new Document("$inc", new Document("seq", 1)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (updated == null) {
            return 1;
        }
        Object v = updated.get("seq");
        return (v instanceof Number) ? ((Number) v).intValue() : 1;
    }

    public void closeConnection() {
        try {
            client.close();
            System.out.println("MongoDB Connection Closed.");
        } catch (MongoException e) {
            System.out.println("Error Closing Connection: " + e.getMessage());
        }
    }
}

