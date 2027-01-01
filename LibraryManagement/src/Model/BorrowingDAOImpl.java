package Model;

import DBConnection.MongoConnect;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.Calendar;
import java.util.Date;

/** MongoDB implementation of BorrowingDAO (collections: borrowed_books, books). */
public class BorrowingDAOImpl implements BorrowingDAO {
    private static final int LOAN_DAYS = 14;
    private static final int MAX_ACTIVE_BORROWINGS = 5;

    private final MongoCollection<Document> borrowings;
    private final MongoCollection<Document> books;
    private final UserDAO userdao;
    private final BookDAO bookdao;

    public BorrowingDAOImpl(UserDAO userDAO, BookDAO bookDAO) {
        MongoConnect db = MongoConnect.getInstance();
        this.borrowings = db.collection(MongoConnect.BORROWED_BOOKS);
        this.books = db.collection(MongoConnect.BOOKS);
        this.userdao = userDAO;
        this.bookdao = bookDAO;
    }

    public BorrowingDAOImpl() {
        this(new UserDAOImpl(), new BookDAOImpl());
    }

    @Override
    public String borrowBook(int bookId, int userId) {
        try {
            if (!userdao.doesUserExist(userId)) {
                return "Sorry, first you have to register using addUser().";
            }
            if (!bookdao.doesBookExist(bookId)) {
                return "Book with ID " + bookId + " not found.";
            }

            // Rule: no borrowing when the user has unpaid fees.
            Document unpaid = borrowings.find(Filters.and(
                    Filters.eq("userId", userId),
                    Filters.eq("isPaid", false),
                    Filters.gt("feesAmount", 0))).first();
            if (unpaid != null) {
                return "You have unpaid fees. Please pay them before borrowing another book.";
            }

            // Rule: prevent duplicate active borrowing of the same book by the same member.
            Document activeSameBook = findLoan(userId, bookId, true);
            if (activeSameBook != null) {
                return "You already have an active borrowing for this book.";
            }

            // Rule: configurable max active borrowings (default 5).
            long activeCount = borrowings.countDocuments(Filters.and(
                    Filters.eq("userId", userId),
                    Filters.eq("isReturned", false)));
            if (activeCount >= MAX_ACTIVE_BORROWINGS) {
                return "Borrowing limit reached. You can have at most " + MAX_ACTIVE_BORROWINGS + " active borrowings.";
            }

            // Atomic stock decrement: only succeeds when a copy is actually available.
            Document stock = books.findOneAndUpdate(
                    Filters.and(Filters.eq("bookId", bookId), Filters.gt("totalBook", 0)),
                    Updates.combine(Updates.inc("totalBook", -1), Updates.set("available", true)),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (stock == null) {
                Book book = bookdao.getBookById(bookId);
                String name = (book == null) ? ("ID " + bookId) : book.getBookName();
                return "Sorry, the book " + name + " is out of stock.";
            }
            // Keep availability flag accurate.
            if (BookDAOImpl.intVal(stock, "totalBook") <= 0) {
                books.updateOne(Filters.eq("bookId", bookId), Updates.set("available", false));
            }

            Date issuedDate = new Date();
            Calendar cal = Calendar.getInstance();
            cal.setTime(issuedDate);
            cal.add(Calendar.DATE, LOAN_DAYS);
            Date returnDate = cal.getTime();

            borrowings.insertOne(new Document()
                    .append("transactionId", MongoConnect.getInstance().nextId(MongoConnect.BORROWED_BOOKS, "transactionId"))
                    .append("userId", userId)
                    .append("bookId", bookId)
                    .append("issuedDate", issuedDate)
                    .append("returnDate", returnDate)
                    .append("actualReturnDate", null)
                    .append("isReturned", false)
                    .append("feesAmount", 0)
                    .append("isPaid", false)
                    .append("borrowingStatus", "ACTIVE")
                    .append("paymentDate", null));
            return "Book borrowed successfully!";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private Document findLoan(int userId, int bookId, boolean activeOnly) {
        Bson filter = activeOnly
                ? Filters.and(Filters.eq("userId", userId), Filters.eq("bookId", bookId), Filters.eq("isReturned", false))
                : Filters.and(Filters.eq("userId", userId), Filters.eq("bookId", bookId));
        // Most recent first so pay/return acts on the latest relevant loan.
        return borrowings.find(filter).sort(new Document("transactionId", -1)).first();
    }

    @Override
    public String returnBook(int bookId, int userId) {
        try {
            // Atomic claim: only one caller can mark an active loan as returned.
            Document loan = borrowings.findOneAndUpdate(
                    Filters.and(Filters.eq("userId", userId), Filters.eq("bookId", bookId), Filters.eq("isReturned", false)),
                    Updates.combine(Updates.set("isReturned", true)),
                    new FindOneAndUpdateOptions().sort(new Document("transactionId", -1)).returnDocument(ReturnDocument.BEFORE));
            if (loan == null) {
                return "You did not borrow this book or it has already been returned.";
            }

            Date expectedReturnDate = loan.getDate("returnDate");
            Date currentDate = new Date();
            long diffInMillies = currentDate.getTime() - expectedReturnDate.getTime();
            int diffDays = (int) Math.floor(diffInMillies / (1000.0 * 60 * 60 * 24));
            int lateFees = (diffDays > 0) ? diffDays * 1 : 0;
            boolean alreadyPaid = Boolean.TRUE.equals(loan.getBoolean("isPaid")) && loan.get("paymentDate") != null;
            if (alreadyPaid) { lateFees = 0; }

            borrowings.updateOne(Filters.eq("_id", loan.get("_id")), Updates.combine(
                    Updates.set("actualReturnDate", currentDate),
                    Updates.set("feesAmount", lateFees),
                    Updates.set("borrowingStatus", "RETURNED"),
                    Updates.set("isPaid", alreadyPaid || lateFees == 0)));

            // Restore inventory.
            Document updatedBook = books.findOneAndUpdate(
                    Filters.eq("bookId", bookId),
                    Updates.inc("totalBook", 1),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (updatedBook != null) {
                books.updateOne(Filters.eq("bookId", bookId), Updates.set("available", true));
            }

            if (lateFees > 0) {
                return "Book returned successfully! Late fee: ₹" + lateFees + " (₹1/day). Please pay the pending fee.";
            }
            return "Book returned successfully!";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Override
    public String viewBorrowedBooks() {
        try {
            StringBuilder result = new StringBuilder("Borrowed Books List \n");
            for (Document doc : borrowings.find()) {
                result.append("User ID: ").append(BookDAOImpl.intVal(doc, "userId"))
                      .append(", Book ID: ").append(BookDAOImpl.intVal(doc, "bookId"))
                      .append(", Issued Date: ").append(doc.getDate("issuedDate"))
                      .append(", Due Date: ").append(doc.getDate("returnDate"))
                      .append(", Fees: Rs.").append(BookDAOImpl.intVal(doc, "feesAmount"))
                      .append(", isReturned: ").append(Boolean.TRUE.equals(doc.getBoolean("isReturned")))
                      .append(", Paid: ").append(Boolean.TRUE.equals(doc.getBoolean("isPaid")) ? "Yes" : "No")
                      .append("\n");
            }
            return result.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Override
    public String checkPendingFees(int userId, int bookId) {
        try {
            Document loan = findLoan(userId, bookId, false);
            if (loan == null) {
                return "No pending fees found for user ID " + userId + " and book ID " + bookId + ".";
            }
            int pendingFees = BookDAOImpl.intVal(loan, "feesAmount");
            boolean isPaid = Boolean.TRUE.equals(loan.getBoolean("isPaid"));
            return "Pending fees for Book ID " + bookId + ": Rs." + pendingFees + "\n" +
                   "Payment Status: " + (isPaid ? "Paid" : "Not Paid");
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Override
    public String payFees(int userId, int bookId, int amount) {
        try {
            // Target the latest unpaid-fee loan for this user+book (stored fee or active overdue).
            Document loan = borrowings.find(Filters.and(
                    Filters.eq("userId", userId),
                    Filters.eq("bookId", bookId),
                    Filters.eq("isPaid", false)))
                    .sort(new Document("transactionId", -1)).first();
            if (loan == null) {
                Document any = findLoan(userId, bookId, false);
                if (any != null && Boolean.TRUE.equals(any.getBoolean("isPaid"))) {
                    return "The fees for Book ID " + bookId + " have already been paid.";
                }
                return "No pending fees found for Book ID " + bookId + " and User ID " + userId + ".";
            }
            int pendingFees = BookDAOImpl.intVal(loan, "feesAmount");
            boolean active = !Boolean.TRUE.equals(loan.getBoolean("isReturned"));
            if (pendingFees <= 0 && active) {
                Date due = loan.getDate("returnDate");
                if (due != null) {
                    long diffDays = (new Date().getTime() - due.getTime()) / (1000 * 60 * 60 * 24);
                    pendingFees = diffDays > 0 ? (int) diffDays * 1 : 0;
                }
            }
            if (pendingFees <= 0) {
                return "No pending fees found for Book ID " + bookId + " and User ID " + userId + ".";
            }
            if (amount < pendingFees) {
                return "Insufficient amount! You need to pay Rs." + pendingFees + ", but you paid Rs." + amount + ".";
            }
            borrowings.updateOne(Filters.eq("_id", loan.get("_id")), Updates.combine(
                    Updates.set("isPaid", true),
                    Updates.set("feesAmount", 0),
                    Updates.set("paymentDate", new Date()),
                    Updates.set("paymentReference", "PAY-" + loan.get("transactionId") + "-" + System.currentTimeMillis())));
            return "Payment successful! Rs." + pendingFees + " has been paid for Book ID " + bookId;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }
}
