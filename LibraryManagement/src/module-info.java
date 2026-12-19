module LibraryManagement {
    // MongoDB Java driver (NoSQL backend; connection URL from .env, see DbConfig)
    requires org.mongodb.driver.sync.client;
    requires org.mongodb.driver.core;
    requires org.mongodb.bson;
    // JDK built-in HTTP server for api.ApiServer (REST bridge for the React frontend)
    requires jdk.httpserver;
}
