import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every check-yourself question in every course says what each wrong answer gets wrong
 * ({@code Step.why}), so a student who misses it learns something more than "not quite".
 */
class LessonChecksTest {

    @Test
    void everyWrongAnswerHasFeedback() {
        int checks = 0;
        for (int c = 0; c < LessonStudio.COURSES.size(); c++) {
            String course = LessonStudio.COURSES.get(c).code();
            for (LessonStudio.LessonDef L : LessonStudio.courseLessons(LessonStudio.buildLessons(null), c)) {
                for (LessonStudio.Step s : L.steps) {
                    LessonStudio.Quiz q = s.quiz;
                    if (q == null) continue;
                    String where = course + " / " + L.title + " / " + s.title;
                    assertNotNull(q.why, where + ": no feedback for its wrong answers");
                    assertEquals(q.options.length, q.why.length, where);
                    for (int k = 0; k < q.options.length; k++) {
                        if (k == q.correct) assertNull(q.why[k], where + ": feedback on the right answer");
                        else assertFalse(q.why[k] == null || q.why[k].isBlank(), where + ": option " + (char) ('A' + k));
                    }
                    checks++;
                }
            }
        }
        assertTrue(checks > 40, "only " + checks + " checks found");
    }
}
