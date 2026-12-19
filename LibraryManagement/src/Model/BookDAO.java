package Model;
import java.util.List;
public interface BookDAO {
    String addBook(Book book);
    String removeBookById(int bookId);
    String updateBook(Book book);

    Book getBookById(int bookId);
    boolean doesBookExist(int bookId);
    List<Book> getAllBooks();
}
