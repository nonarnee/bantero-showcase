package com.bantero.post;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface PostRepository extends JpaRepository<Post, UUID> {

    /** 작성자를 함께 읽는다(open-in-view 를 껐으므로 지연 로딩에 기대지 않는다). */
    @Query("select p from Post p join fetch p.author where p.id = :id")
    Optional<Post> findWithAuthorById(UUID id);
}
