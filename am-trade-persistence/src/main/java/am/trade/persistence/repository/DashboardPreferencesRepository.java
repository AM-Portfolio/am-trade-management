package am.trade.persistence.repository;

import am.trade.common.models.DashboardPreferences;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Repository for dashboard preferences
 */
@Repository
public interface DashboardPreferencesRepository extends MongoRepository<DashboardPreferences, String> {

    /**
     * Find dashboard preferences by user ID
     *
     * @param userId User ID
     * @return Optional containing dashboard preferences if found
     */
    Optional<DashboardPreferences> findByUserId(String userId);

    /**
     * Find all dashboard preference documents for a user ordered newest first.
     *
     * @param userId User ID
     * @return List of matching dashboard preferences
     */
    List<DashboardPreferences> findAllByUserIdOrderByUpdatedAtDesc(String userId);

    /**
     * Delete dashboard preferences by user ID
     *
     * @param userId User ID
     */
    void deleteByUserId(String userId);
}
