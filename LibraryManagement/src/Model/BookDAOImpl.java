package Model;

import DBConnection.MongoConnect;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** MongoDB implementation of BookDAO (collection: books). */
public class BookDAOImpl implements BookDAO {
    private final MongoCollection<Document> books;

    public BookDAOImpl() {
        this.books = MongoConnect.getInstance().collection(MongoConnect.BOOKS);
    }

    public static int intVal(Document doc, String field) {
        Object v = doc.get(field);
        return (v instanceof Number) ? ((Number) v).intValue() : 0;
    }

    static Integer intObj(Document doc, String field) {
        Object v = doc.get(field);
        return (v instanceof Number) ? ((Number) v).intValue() : null;
    }

    static Book toBook(Document doc) {
        Book b = new Book(
            intVal(doc, "bookId"),
            doc.getString("bookName"),
            doc.getString("author"),
            Boolean.TRUE.equals(doc.getBoolean("available")),
            intVal(doc, "totalBook"),
            intVal(doc, "publisherId"),
            intVal(doc, "amount"),
            intVal(doc, "domainId"),
            intVal(doc, "shelfNo")
        );
        b.setIsbn(doc.getString("isbn"));
        b.setDescription(doc.getString("description"));
        b.setCoverImage(doc.getString("coverImage"));
        b.setCategory(doc.getString("category"));
        b.setLanguage(doc.getString("language"));
        b.setPublicationYear(intObj(doc, "publicationYear"));
        return b;
    }

    private static Document toDoc(Book book, int id) {
        Document doc = new Document()
            .append("bookId", id)
            .append("bookName", book.getBookName())
            .append("author", book.getAuthor())
            .append("available", book.getTotalBook() > 0 && book.getAvailable())
            .append("totalBook", book.getTotalBook())
            .append("publisherId", book.getPublizerId())
            .append("amount", book.getAmount())
            .append("domainId", book.getDomainId())
            .append("shelfNo", book.getShelfNo())
            .append("updatedAt", new Date());
        // Optional metadata: store when present.
        if (book.getIsbn() != null) doc.append("isbn", book.getIsbn());
        if (book.getDescription() != null) doc.append("description", book.getDescription());
        if (book.getCoverImage() != null) doc.append("coverImage", book.getCoverImage());
        if (book.getCategory() != null) doc.append("category", book.getCategory());
        if (book.getLanguage() != null) doc.append("language", book.getLanguage());
        if (book.getPublicationYear() != null) doc.append("publicationYear", book.getPublicationYear());
        return doc;
    }

    @Override
    public String addBook(Book book) {
        int newId = MongoConnect.getInstance().nextId(MongoConnect.BOOKS, "bookId");
        Document doc = toDoc(book, newId);
        doc.append("createdAt", new Date());
        books.insertOne(doc);
        return "Book added successfully.";
    }

    @Override
    public String updateBook(Book book) {
        if (!doesBookExist(book.getBookId())) {
            return "Book not found.";
        }
        List<Bson> sets = new ArrayList<>();
        sets.add(Updates.set("bookName", book.getBookName()));
        sets.add(Updates.set("author", book.getAuthor()));
        sets.add(Updates.set("available", book.getTotalBook() > 0 && book.getAvailable()));
        sets.add(Updates.set("totalBook", book.getTotalBook()));
        sets.add(Updates.set("publisherId", book.getPublizerId()));
        sets.add(Updates.set("amount", book.getAmount()));
        sets.add(Updates.set("domainId", book.getDomainId()));
        sets.add(Updates.set("shelfNo", book.getShelfNo()));
        sets.add(Updates.set("isbn", book.getIsbn()));
        sets.add(Updates.set("description", book.getDescription()));
        sets.add(Updates.set("coverImage", book.getCoverImage()));
        sets.add(Updates.set("category", book.getCategory()));
        sets.add(Updates.set("language", book.getLanguage()));
        sets.add(Updates.set("publicationYear", book.getPublicationYear()));
        sets.add(Updates.set("updatedAt", new Date()));
        books.updateOne(Filters.eq("bookId", book.getBookId()), Updates.combine(sets));
        return "Book updated successfully.";
    }

    @Override
    public String removeBookById(int bookId) {
        // Safety: do not delete a book that has active borrowings.
        MongoCollection<Document> borrowings = MongoConnect.getInstance().collection(MongoConnect.BORROWED_BOOKS);
        Document active = borrowings.find(Filters.and(Filters.eq("bookId", bookId), Filters.eq("isReturned", false))).first();
        if (active != null) {
            return "Cannot remove this book because it has active borrowings.";
        }
        long deleted = books.deleteOne(Filters.eq("bookId", bookId)).getDeletedCount();
        return deleted > 0 ? "Book removed successfully." : "Book not found.";
    }

    @Override
    public boolean doesBookExist(int bookId) {
        return books.find(Filters.eq("bookId", bookId)).first() != null;
    }

    @Override
    public Book getBookById(int bookId) {
        Document doc = books.find(Filters.eq("bookId", bookId)).first();
        return doc == null ? null : toBook(doc);
    }

    @Override
    public List<Book> getAllBooks() {
        List<Book> result = new ArrayList<>();
        for (Document doc : books.find()) {
            result.add(toBook(doc));
        }
        return result;
    }
}
