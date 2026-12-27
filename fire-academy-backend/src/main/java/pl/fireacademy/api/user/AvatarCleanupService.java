package pl.fireacademy.api.user;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.fireacademy.domain.user.UserRepository;
import pl.fireacademy.infrastructure.storage.OrphanFileSweeper;

/**
 * Removes avatars no account points at: a crash between storing the file and saving its name leaves one
 * behind. Avatars are public, so such a file would otherwise stay readable even after the account is gone.
 */
@Service
public class AvatarCleanupService {

    private final UserRepository userRepository;
    private final OrphanFileSweeper sweeper;

    public AvatarCleanupService(UserRepository userRepository, OrphanFileSweeper sweeper) {
        this.userRepository = userRepository;
        this.sweeper = sweeper;
    }

    @Transactional(readOnly = true)
    public int deleteOrphans() {
        return sweeper.sweep(UserService.AVATAR_FOLDER, userRepository.findAllAvatarFilenames());
    }
}
