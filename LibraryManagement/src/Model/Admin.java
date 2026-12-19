package Model;

public class Admin extends User {
    public Admin(int userId, String userName, String email) {
        super(userId, userName, email, "Admin");
    }

    @Override
    public String getRole() {
        return "Admin";
    }
}
