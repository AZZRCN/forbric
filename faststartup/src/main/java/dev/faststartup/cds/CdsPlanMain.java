package dev.faststartup.cds;

import java.nio.file.Path;

/**
 * Prints the same AppCDS plan as {@code /faststartup cds}, without starting a
 * game. Handy for a launcher-side one-time generation run.
 *
 * <p>Usage: {@code gradlew cdsPlan -Parchive=...} or run the class directly.
 */
public final class CdsPlanMain {

    public static void main(String[] args) {
        Path archive = args.length > 0
                ? Path.of(args[0])
                : Path.of(System.getProperty("user.dir"), "build", "faststartup", "profile.jsa");
        CdsSupport.Plan plan = CdsSupport.buildPlan(archive);
        System.out.println("archive          = " + plan.archive());
        System.out.println("exactArgv        = " + plan.exactArgv());
        System.out.println("main             = " + plan.mainCommand());
        System.out.println();
        System.out.println("1) one-time generate, run the game once with:");
        System.out.println(plan.generateCommandLine());
        System.out.println();
        System.out.println("2) add this JVM argument to the same launcher profile afterwards:");
        System.out.println(plan.useJvmArg());
    }

    private CdsPlanMain() {}
}
