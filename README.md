Library Management System (Console-Based Java Project)

This is a console-based Java application implementing a Library Management System using OOPs principles, a MongoDB (NoSQL) database, DAO and MVC design patterns. The system allows normal users to borrow and return books with fee calculations, and librarians to manage the book collection.

The React frontend lives in the sibling folder `../Library_application`.

Features

 Normal User
-  View available books
-  Borrow a book (with issue date & due date)
-  Return a book
-  View fine amount if return is delayed

 Librarian
-  Add new books to the library
-  Update book details
-  View all borrowed books and users

Concepts Used
- Object-Oriented Programming (OOP):
  - Encapsulation
  - Inheritance
  - Polymorphism
  - Abstraction
- MVC Architecture (Model-View-Controller)
- DAO Pattern (Data Access Object)
- MongoDB Integration using the official MongoDB Java driver (NoSQL)
- Modular Code Structure (JPMS module `LibraryManagement`)

Database: library_db (MongoDB, configured via `.env` — see below)
- Collections:
  - books - stores book details (bookId, bookName, author, available, totalBook, publisherId, amount, domainId, shelfNo)
  - users - stores user and librarian data (userId, userName, email, password_hash, role)
  - borrowed_books - tracks book issues and returns (transactionId, userId, bookId, issuedDate, returnDate, actualReturnDate, isReturned, feesAmount, isPaid)

> Earlier versions used MySQL + JDBC. The data layer (`DBConnection/MongoConnect.java` + `DbConfig.java`, and the `*DAOImpl` classes) now runs entirely on MongoDB; the DAO interfaces, controllers and console views are unchanged. The old `DBConnect.java` (JDBC) has been removed.

How to Run (Windows PowerShell):

 Prerequisites:
 - JDK 21+ (`java -version`)
 - MongoDB server running locally (default port 27017), or any reachable MongoDB instance

 1. Configure the database connection in `.env` (repo root, copy `.env.example`):
        MONGODB_URI=mongodb://localhost:27017
        MONGO_DB_NAME=library_db
    Real environment variables with the same names override `.env` values.
    `DbConfig` searches the working directory and parent folders for `.env`.

 2. Get the MongoDB driver JARs into `LibraryManagement/lib/` (already present
    in this workspace; normally downloaded from Maven Central:
    org.mongodb mongodb-driver-sync / mongodb-driver-core / bson 5.17.0,
    bson-record-codec 5.17.0, org.slf4j slf4j-api 1.7.36).

 3. Compile (from the inner LibraryManagement folder's `src` directory):
        cd LibraryManagement\LibraryManagement\src
        $mp = (Get-ChildItem ..\lib\*.jar | ForEach-Object FullName) -join ';'
        $files = Get-ChildItem -Recurse -Filter *.java | ForEach-Object FullName
        javac --module-path $mp -d ..\bin $files

 4. Run:
        java --module-path "..\bin;$mp" --module LibraryManagement/Main.Main

    You should see "MongoDB Connected Successfully! database=library_db"
    followed by the Welcome / Login as Librarian-or-User menu.

Docker (single command):
 - Requires Docker (Engine + Compose v2) — on this machine it runs inside
   the WSL2 Ubuntu venv; see `venv/README.md` in this repo.
 - From this repo root:  docker compose up --build
   This starts MongoDB (`mongo` service, data in the `mongo-data` volume)
   and the backend container (`Dockerfile`: Temurin JDK build stage ->
   JRE runtime) running the HTTP API server `api.ApiServer` on port 8080
   (the React frontend's only data source), wiring
   MONGODB_URI=mongodb://mongo:27017 via compose environment variables.
 - The interactive console app (`Main.Main`) is run locally with the
   `java --module ... Main.Main` command above instead.
 - Stop with Ctrl+C, clean up with `docker compose down` (-v also wipes DB data).
