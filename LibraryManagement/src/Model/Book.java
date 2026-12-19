package Model;

public class Book {
    private int bookId;
    private String bookname;
    private String author;
    private boolean Available;
    private int totalBook = 0;
    private int publizerId;
    private int amount;
    private int domainId;
    private int shelfNo; // shelf number (was Domains.selfNo via SQL JOIN; now a field on the book document)

    // Optional metadata (backward compatible with existing records).
    private String isbn;
    private String description;
    private String coverImage;
    private String category;
    private String language;
    private Integer publicationYear;

    public Book(int bookId, String bookname, String author, boolean Available, int totalBook,
            int publizerId, int amount, int domainId) {
        this(bookId, bookname, author, Available, totalBook, publizerId, amount, domainId, 0);
    }

    public Book(int bookId, String bookname, String author, boolean Available, int totalBook,
            int publizerId, int amount, int domainId, int shelfNo) {
        this.bookId = bookId;
        this.bookname = bookname;
        this.author = author;
        this.Available = Available;
        this.totalBook = totalBook;
        this.publizerId = publizerId;
        this.amount = amount;
        this.domainId = domainId;
        this.shelfNo = shelfNo;
    }

    public Book(Book other) {
        this.bookId = other.bookId;
        this.bookname = other.bookname;
        this.author = other.author;
        this.Available = other.Available;
        this.totalBook = other.totalBook;
        this.publizerId = other.publizerId;
        this.amount = other.amount;
        this.domainId = other.domainId;
        this.shelfNo = other.shelfNo;
        this.isbn = other.isbn;
        this.description = other.description;
        this.coverImage = other.coverImage;
        this.category = other.category;
        this.language = other.language;
        this.publicationYear = other.publicationYear;
    }

    public int getBookId() { return bookId; }
    public String getBookName() { return bookname; }
    public String getAuthor() { return author; }
    public boolean isAvailable() { return Available; }
    public int getTotalBook() { return totalBook; }
    public int getPublizerId() { return publizerId; }
    public int getAmount() { return amount; }
    public int getDomainId() { return domainId; }
    public int getShelfNo() { return shelfNo; }
    public void setShelfNo(int shelfNo) { this.shelfNo = shelfNo; }

    public int decrementTotalBook() {
        if (totalBook > 0) {
            totalBook--;
        }
        return totalBook;
    }

    public boolean getAvailable() { return Available; }
    public void setAvailable(boolean available) { this.Available = available; }
    public boolean isAvailable(int count) { return count != 0; }
    public void setBookId(int bookId) { this.bookId = bookId; }
    public void setBookName(String bookname) { this.bookname = bookname; }
    public void setauthor(String author) { this.author = author; }
    public void incrementTotalBook() { this.totalBook++; }
    public void setpublizerId(int publizedId) { this.publizerId = publizedId; }
    public void setAmount(int amount) { this.amount = amount; }
    public void setdomainId(int domainId) { this.domainId = domainId; }

    public String getIsbn() { return isbn; }
    public void setIsbn(String isbn) { this.isbn = isbn; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getCoverImage() { return coverImage; }
    public void setCoverImage(String coverImage) { this.coverImage = coverImage; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getLanguage() { return language; }
    public void setLanguage(String language) { this.language = language; }
    public Integer getPublicationYear() { return publicationYear; }
    public void setPublicationYear(Integer publicationYear) { this.publicationYear = publicationYear; }

    public String toString() {
        return "Book ID: " + bookId + "\n" +
                "Name: " + bookname + "\n" +
                "Author: " + author + "\n" +
                "Publisher ID: " + publizerId + "\n" +
                "Amount: " + amount + "\n" +
                "Domain ID: " + domainId + "\n" +
                "Shelf No: " + shelfNo + "\n" +
                "Total Copies: " + totalBook + "\n" +
                "Available: " + Available + "\n";
    }
}
