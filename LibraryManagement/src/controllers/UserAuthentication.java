package controllers;

import Model.User;
import Model.UserDAO;
import Model.UserDAOImpl;



/**
 * Authentication helper backed by UserDAO (MongoDB users collection).
 * Kept for compatibility; the console views use UserDAO directly.
 */
public class UserAuthentication {
    private final UserDAO userdao = new UserDAOImpl();

    public int registerUser(User user, String password) {
        try {
            if (userdao.addUser(user, password).equals("User added successfully.")) {
                return user.getUserId();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return -1;
    }

    public User loginUser(String email, String password) {
        return userdao.loginUser(email, password);
    }
}
