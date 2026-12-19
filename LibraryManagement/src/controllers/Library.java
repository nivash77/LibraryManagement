package controllers;

import DBConnection.MongoConnect;
import Model.Book;
import Model.BookDAO;
import Model.BookDAOImpl;
import Model.BorrowingDAO;
import Model.BorrowingDAOImpl;
import Model.User;
import Model.UserDAO;
import Model.UserDAOImpl;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.List;

/**
 * Legacy all-in-one library controller, migrated from raw SQL to MongoDB.
 *
 * Most operations now delegate to the DAO layer (BookDAO/UserDAO/BorrowingDAO
 * Mongo implementations) so there is a single borrowing/fee rule set:
 * borrow -> due in 14 days; return records any ₹1/day late fee; fees are
 * then paid via payFees. (This replaces the older duplicate logic that
 * required paying before returning.)
 *
 * Kept for compatibility with the commented-out usage in Main.java;
 * the active console flow uses LibraryController + the DAOs directly.
 */
public class Library {
    private final BookDAO bookDAO = new BookDAOImpl();
    private final UserDAO userDAO = new UserDAOImpl();
    private final BorrowingDAO borrowingDAO = new BorrowingDAOImpl(userDAO, bookDAO);
    private final MongoCollection<Document> books =
            MongoConnect.getInstance().collection(MongoConnect.BOOKS);

    public String addBook(Book bookItems) {
        try {
            Document existing = books.find(Filters.and(
                    Filters.eq("bookName", bookItems.getBookName()),
                    Filters.eq("author", bookItems.getAuthor()))).first();
            if (existing != null) {
                int updated = BookDAOImpl.intVal(existing, "totalBook") + bookItems.getTotalBook();
                books.updateOne(Filters.eq("_id", existing.get("_id")), Updates.combine(
                        Updates.set("totalBook", updated),
                        Updates.set("available", updated > 0)));
                return "Book already exists. Total count updated to " + updated + ".";
            }
            return bookDAO.addBook(bookItems);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    public String getBook(int bookId) {
        Book book = bookDAO.getBookById(bookId);
        return book == null ? "Book is currently not present in the library." : formatBookDetails(book);
    }

    public String addUser(User user, String password) {
        try {
            for (User existing : userDAO.getAllUsers()) {
                if (user.getEmail() != null && user.getEmail().equals(existing.getEmail())) {
                    return "User with email: " + user.getEmail() + " already exists.";
                }
            }
            String result = userDAO.addUser(user, password);
            return "User added successfully.".equals(result)
                    ? "User " + user.getUserName() + " added successfully!"
                    : result;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    public String removeBookById(int bookId) {
        Document doc = books.find(Filters.eq("bookId", bookId)).first();
        if (doc == null) {
            return "Book not found with ID: " + bookId;
        }
        int total = BookDAOImpl.intVal(doc, "totalBook");
        if (total > 1) {
            books.updateOne(Filters.eq("bookId", bookId), Updates.combine(
                    Updates.inc("totalBook", -1),
                    Updates.set("available", total - 1 > 0)));
            return "Book count updated for ID: " + bookId + ", removed one book";
        }
        books.deleteOne(Filters.eq("bookId", bookId));
        return "Book with ID: " + bookId + " removed successfully.";
    }

    public String removeBookByName(String bookName) {
        Document doc = books.find(Filters.eq("bookName", bookName)).first();
        if (doc == null) {
            return "Book not found with name: " + bookName;
        }
        return removeBookById(BookDAOImpl.intVal(doc, "bookId"));
    }

    public String borrowBook(int bookId, int userId) {
        return borrowingDAO.borrowBook(bookId, userId);
    }

    public String getAllUsers() {
        try {
            List<User> users = userDAO.getAllUsers();
            if (users.isEmpty()) {
                return "No users found in the database.";
            }
            StringBuilder result = new StringBuilder(" All Registered Users:\n");
            for (User user : users) {
                result.append(" ID: ").append(user.getUserId())
                      .append(" | Name: ").append(user.getUserName())
                      .append(" | Email: ").append(user.getEmail())
                      .append(" | Role: ").append(user.getRole())
                      .append("\n");
            }
            return result.toString();
        } catch (Exception e) {
            return "Error retrieving users: " + e.getMessage();
        }
    }

    public String viewAllUsers() {
        return getAllUsers();
    }

    public String viewBorrowedBooks() {
        return borrowingDAO.viewBorrowedBooks();
    }

    public String returnBook(int bookId, int userId) {
        return borrowingDAO.returnBook(bookId, userId);
    }

    public String checkPendingFees(int userId, int bookId) {
        return borrowingDAO.checkPendingFees(userId, bookId);
    }

    public String payFees(int userId, int bookId, int amount) {
        return borrowingDAO.payFees(userId, bookId, amount);
    }

    private String formatBookDetails(Book book) {
        return "Book Details:\n" +
               "Book ID: " + book.getBookId() + "\n" +
               "Name: " + book.getBookName() + "\n" +
               "Author: " + book.getAuthor() + "\n" +
               "TotalNumber: " + book.getTotalBook() + "\n" +
               "ShelfNo: " + book.getShelfNo() + "\n" +
               "Available: " + book.getAvailable();
    }
}
