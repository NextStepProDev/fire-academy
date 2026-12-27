package pl.fireacademy.api.trainingcalendar;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.domain.training.PersonalTraining;
import pl.fireacademy.domain.training.PersonalTrainingRepository;
import pl.fireacademy.domain.training.TrainingComment;
import pl.fireacademy.domain.training.TrainingCommentRepository;
import pl.fireacademy.domain.training.TrainingKind;
import pl.fireacademy.domain.user.User;
import pl.fireacademy.domain.user.UserRole;
import pl.fireacademy.infrastructure.storage.FileStorageService;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** What one account may put into the shared memory, disk and database (audit of the 1-on-1 calendar, 2026-12-27). */
class CalendarLimitsIntegrationTest extends BaseIntegrationTest {

    private static final LocalDate TOMORROW = LocalDate.now().plusDays(1);
    private static final String AVATARS = "avatars";

    @Autowired private PersonalTrainingRepository trainingRepository;
    @Autowired private TrainingCommentRepository commentRepository;
    @Autowired private pl.fireacademy.api.user.AvatarCleanupService avatarCleanup;
    @Autowired private pl.fireacademy.domain.training.AthleteGoalRepository goalRepository;
    @Autowired private AthleteGoalService goalService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoSpyBean private FileStorageService storage;

    private String client(String email) {
        String token = createUserAndGetToken(email, "Ala", "Testowa", UserRole.USER);
        User user = user(email);
        user.setAthlete(true);
        user.grantTrainingConsent();
        userRepository.save(user);
        return token;
    }

    private User user(String email) {
        return userRepository.findByEmail(email).orElseThrow();
    }

    private PersonalTraining entry(User athlete, LocalDate date) {
        return trainingRepository.save(new PersonalTraining(athlete, TrainingKind.TRAINING, date, "Bieg", false));
    }

    private void fill(User athlete, LocalDate date) {
        IntStream.range(0, PersonalTrainingService.MAX_ENTRIES_PER_DAY).forEach(i -> entry(athlete, date));
    }

    private int send(String token, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
                     String body) throws Exception {
        return mockMvc.perform(request.header("Authorization", "Bearer " + token)
                .contentType(APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus();
    }

    private static byte[] jpeg() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(60, 80, BufferedImage.TYPE_INT_RGB), "jpg", out);
        return out.toByteArray();
    }

    private int sendPhoto(String token, UUID trainingId, String caption) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.multipart("/api/user/my-training/photos")
                .file(new MockMultipartFile("file", "g.jpg", "image/jpeg", jpeg()))
                .param("trainingId", trainingId.toString()).param("body", caption)
                .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    private int sendAvatar(String token) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.multipart("/api/user/me/avatar")
                .file(new MockMultipartFile("file", "a.jpg", "image/jpeg", jpeg()))
                .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    @Test
    void shouldRefuseAnotherEntryInAFullDayWhicheverWayItArrives() throws Exception {
        String token = client("full-day@fireacademy.test");
        User athlete = user("full-day@fireacademy.test");
        fill(athlete, TOMORROW);
        PersonalTraining elsewhere = entry(athlete, TOMORROW.minusDays(7));
        String date = TOMORROW.toString();

        assertEquals(409, send(token, post("/api/user/my-training/trainings"),
            "{\"date\":\"" + date + "\",\"title\":\"Bieg\"}"), "create");
        assertEquals(409, send(token, post("/api/user/my-training/trainings/" + elsewhere.getId() + "/duplicate"),
            "{}"), "duplicate one week ahead");
        for (String mode : List.of("COPY", "MOVE")) {
            assertEquals(409, send(token, post("/api/user/my-training/trainings/paste"),
                "{\"sourceId\":\"" + elsewhere.getId() + "\",\"targetDate\":\"" + date + "\",\"mode\":\"" + mode + "\"}"),
                "paste " + mode);
        }
        assertEquals(409, send(token, put("/api/user/my-training/trainings/" + elsewhere.getId()),
            "{\"date\":\"" + date + "\",\"title\":\"Bieg\",\"version\":" + elsewhere.getVersion() + "}"), "re-date");
        assertEquals(PersonalTrainingService.MAX_ENTRIES_PER_DAY,
            trainingRepository.countByAthleteIdAndDate(athlete.getId(), TOMORROW));
    }

    @Test
    void shouldStillEditAnEntryInsideAFullDay() throws Exception {
        String token = client("edit-full-day@fireacademy.test");
        User athlete = user("edit-full-day@fireacademy.test");
        fill(athlete, TOMORROW);
        PersonalTraining one = trainingRepository.findRange(athlete.getId(), TOMORROW, TOMORROW).getFirst();

        assertEquals(200, send(token, put("/api/user/my-training/trainings/" + one.getId()),
            "{\"date\":\"" + TOMORROW + "\",\"title\":\"Marsz\",\"version\":" + one.getVersion() + "}"));
        assertEquals(200, send(token, post("/api/user/my-training/trainings/paste"),
            "{\"sourceId\":\"" + one.getId() + "\",\"targetDate\":\"" + TOMORROW + "\",\"mode\":\"MOVE\"}"));
    }

    @Test
    void shouldRefuseAnotherCommentInAFullThread() throws Exception {
        String token = client("full-thread@fireacademy.test");
        User athlete = user("full-thread@fireacademy.test");
        PersonalTraining training = entry(athlete, TOMORROW);
        commentRepository.saveAll(IntStream.range(0, PersonalTrainingService.MAX_COMMENTS_PER_TRAINING)
            .mapToObj(i -> new TrainingComment(training, athlete, false, "ok")).toList());

        assertEquals(409, send(token, post("/api/user/my-training/trainings/" + training.getId() + "/comments"),
            "{\"body\":\"jeszcze jeden\"}"));
        assertEquals(409, sendPhoto(token, training.getId(), "zdjęcie"));
    }

    @Test
    void shouldLeaveNoFileBehindWhenAPhotoCannotBeSaved() throws Exception {
        String token = client("caption@fireacademy.test");
        PersonalTraining training = entry(user("caption@fireacademy.test"), TOMORROW);
        Set<String> before = storage.listFilenames(TrainingPhotoService.FOLDER);

        assertEquals(400, sendPhoto(token, training.getId(), "a".repeat(TrainingComment.MAX_BODY_LENGTH + 1)));
        // Passes the length check and is refused by the database, after the file is already stored
        assertNotEquals(201, sendPhoto(token, training.getId(), "a\0b"));

        assertEquals(before, storage.listFilenames(TrainingPhotoService.FOLDER));
        assertEquals(201, sendPhoto(token, training.getId(), "a".repeat(TrainingComment.MAX_BODY_LENGTH)));
    }

    /** Decoding waits up to ten seconds for its turn; a held connection would stop everybody else. */
    @Test
    void shouldHoldNoDatabaseConnectionWhileAnImageIsDecoded() throws Exception {
        String token = client("no-tx@fireacademy.test");
        PersonalTraining training = entry(user("no-tx@fireacademy.test"), TOMORROW);
        var insideTransaction = new AtomicBoolean();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            calls.incrementAndGet();
            insideTransaction.compareAndSet(false, TransactionSynchronizationManager.isActualTransactionActive());
            return call.callRealMethod();
        }).when(storage).storeImage(eq(TrainingPhotoService.FOLDER), any(), any());
        doAnswer(call -> {
            calls.incrementAndGet();
            insideTransaction.compareAndSet(false, TransactionSynchronizationManager.isActualTransactionActive());
            return call.callRealMethod();
        }).when(storage).store(eq(AVATARS), any());

        assertEquals(201, sendPhoto(token, training.getId(), "ok"));
        assertEquals(200, sendAvatar(token));

        assertEquals(2, calls.get());
        assertFalse(insideTransaction.get());
    }

    @Test
    void shouldKeepThePhotoLimitWhenUploadsArriveTogether() throws Exception {
        String token = client("burst@fireacademy.test");
        PersonalTraining training = entry(user("burst@fireacademy.test"), TOMORROW);
        Set<String> before = storage.listFilenames(TrainingPhotoService.FOLDER);

        List<Integer> statuses = together(6, () -> sendPhoto(token, training.getId(), "ok"));

        assertEquals(3, statuses.stream().filter(s -> s == 201).count(), statuses.toString());
        assertEquals(3, commentRepository.countPhotosForTraining(training.getId()));
        assertEquals(before.size() + 3, storage.listFilenames(TrainingPhotoService.FOLDER).size());
    }

    @Test
    void shouldKeepOnlyOneAvatarFileWhenUploadsArriveTogether() throws Exception {
        String token = createUserAndGetToken("avatars@fireacademy.test", "Ala", "Testowa", UserRole.USER);
        Set<String> before = storage.listFilenames(AVATARS);

        List<Integer> statuses = together(5, () -> sendAvatar(token));

        assertEquals(List.of(200, 200, 200, 200, 200), statuses);
        List<String> added = new ArrayList<>(storage.listFilenames(AVATARS));
        added.removeAll(before);
        assertEquals(List.of(user("avatars@fireacademy.test").getAvatarFilename()), added);
    }

    @Test
    void shouldSweepAvatarsNoAccountPointsAt() throws Exception {
        String token = createUserAndGetToken("sweep@fireacademy.test", "Ala", "Testowa", UserRole.USER);
        assertEquals(200, sendAvatar(token));
        String used = user("sweep@fireacademy.test").getAvatarFilename();
        Path folder = Path.of(System.getProperty("java.io.tmpdir"), "fire-academy-test-uploads", AVATARS);
        FileTime old = FileTime.from(Instant.now().minusSeconds(7200));
        Files.setLastModifiedTime(folder.resolve(used), old);
        String orphan = UUID.randomUUID() + ".jpg";
        Files.write(folder.resolve(orphan), new byte[]{1});
        Files.setLastModifiedTime(folder.resolve(orphan), old);
        String fresh = UUID.randomUUID() + ".jpg";
        Files.write(folder.resolve(fresh), new byte[]{1});

        avatarCleanup.deleteOrphans();

        assertTrue(storage.exists(AVATARS, used), "an avatar in use must stay");
        assertFalse(storage.exists(AVATARS, orphan));
        assertTrue(storage.exists(AVATARS, fresh), "an upload in progress must stay");
        Files.delete(folder.resolve(fresh));
    }

    /** The coach closes the goal by hand while a weigh-in is about to close it automatically. */
    @Test
    void shouldNotLetAWeighInOverwriteTheCoachsDecision() throws Exception {
        client("goal@fireacademy.test");
        User athlete = user("goal@fireacademy.test");
        var goal = goalRepository.save(pl.fireacademy.domain.training.AthleteGoal.weightGoal(athlete,
            pl.fireacademy.domain.training.GoalHorizon.SHORT, "Zejść do 75", null,
            new java.math.BigDecimal("75"), new java.math.BigDecimal("80")));
        LocalDate coachsDate = LocalDate.now().minusDays(3);
        var trend = new AthleteWeightService.TrendSnapshot(new java.math.BigDecimal("74"), 7);

        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?> weighIn = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.update("UPDATE athlete_goals SET achieved_at = ?, content = 'Brawo' WHERE id = ?",
                    coachsDate, goal.getId());
                Future<?> running = executor.submit(() -> goalService.evaluateWeightGoals(athlete.getId(), trend));
                waitUntilFinishedOrBlocked(running);
                return running;
            });
            weighIn.get();
        }

        var after = goalRepository.findById(goal.getId()).orElseThrow();
        assertEquals("Brawo", after.getContent());
        assertEquals(coachsDate, after.getAchievedAt());
        assertFalse(after.isAchievedAutomatically());
    }

    /** Between the update and its commit another request reads the old role and caches it again. */
    @Test
    void shouldForgetTheOldRoleOnceTheChangeIsCommitted() throws Exception {
        String token = createUserAndGetToken("demoted@fireacademy.test", "Jan", "Testowy", UserRole.ADMIN);
        UUID id = user("demoted@fireacademy.test").getId();
        var filter = webApplicationContext.getBean(pl.fireacademy.infrastructure.security.JwtAuthenticationFilter.class);

        try (var executor = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                jdbcTemplate.update("UPDATE users SET role = 'USER' WHERE id = ?", id);
                filter.evictUser(id);
                assertEquals(200, uncheckedGet(executor, () -> adminStatus(token)), "not committed yet");
            });
        }

        assertEquals(403, adminStatus(token));
    }

    private int adminStatus(String token) throws Exception {
        return mockMvc.perform(get("/api/admin/instructors").header("Authorization", "Bearer " + token))
            .andReturn().getResponse().getStatus();
    }

    private static <T> T uncheckedGet(java.util.concurrent.ExecutorService executor, Callable<T> work) {
        try {
            return executor.submit(work).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Integer> together(int count, Callable<Integer> request) throws Exception {
        try (var executor = Executors.newFixedThreadPool(count)) {
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> done : executor.invokeAll(java.util.Collections.nCopies(count, request))) {
                statuses.add(done.get());
            }
            return statuses;
        }
    }

    /** Bounded, so a request that never waits for the row fails the assertions instead of hanging the test. */
    private void waitUntilFinishedOrBlocked(Future<?> running) {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (!running.isDone() && System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.onSpinWait();
        }
    }
}
