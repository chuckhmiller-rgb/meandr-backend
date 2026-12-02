package com.meandr.meandrDataServices.repository;

import com.meandr.meandrDataServices.model.UserRoute;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.repository.query.Param;

@Repository
public interface UserRouteRepository extends JpaRepository<UserRoute, Long> {

    List<UserRoute> findByUserNameOrderByCreatedAtDesc(String userName);

    List<UserRoute> findByUserNameAndIsSavedTrueOrderByCreatedAtDesc(String userName);

    List<UserRoute> findByUserNameAndIsSavedFalseOrderByCreatedAtDesc(String userName);

    List<UserRoute> findByUserNameAndDeletedFalseOrderByCreatedAtDesc(String userName);

    //List<UserRoute> findByUsernameAndDeletedFalse(String userName);
    @Query("SELECT r FROM UserRoute r WHERE r.deleted = true AND r.deletedAt < :cutoff")
    List<UserRoute> findSoftDeletedBefore(@Param(value = "cutoff") LocalDateTime cutoff);

    Optional<UserRoute> findByUserNameAndRouteName(String userName, String routeName);

    Optional<UserRoute> findByUserName(String userName);

    Optional<UserRoute> findByIdAndUserName(Long userId, String userName);

    List<UserRoute> findByIsSavedFalseAndCreatedAtBefore(LocalDateTime cutoff);

    List<UserRoute> findByIsSavedFalseAndExpiresAtBefore(LocalDateTime now);

    @Query("SELECT r FROM UserRoute r WHERE r.isSaved = false AND (r.userName IS NULL OR r.userName = '') AND r.createdAt < :cutoff")
    List<UserRoute> findOwnerlessUnsavedBefore(@Param("cutoff") LocalDateTime cutoff);

    @Query("SELECT DISTINCT r.userName FROM UserRoute r WHERE r.isSaved = false AND r.userName IS NOT NULL AND r.userName <> ''")
    List<String> findUserNamesWithUnsavedRoutes();
}
