package com.engilyin.csvbank;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class DailyDollarBalanceProducer {

    private static final String DEFAULT_RESOURCE_DIR = "csv";

    private final DateTimeFormatter dotDateFormat = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.US);

    public static void main(String[] args) {
        var processor = new DailyDollarBalanceProducer();

        try {
            processor.process(args);
        } catch (Exception ex) {
            log.error("Failed to create daily dollar balance: {}", ex.getMessage(), ex);
            System.exit(1);
        }
    }

    private void process(String[] args) throws IOException, URISyntaxException {
        CliOptions options = CliOptions.parse(args);

        BalanceInfo[] operations = loadOperations(options);
        if (operations.length == 0) {
            log.warn("No operations detected in provided CSV input");
            return;
        }
        log.info("{} operations loaded", operations.length);

        LocalDate operationsStart = Arrays.stream(operations)
                .map(BalanceInfo::getFrom)
                .min(LocalDate::compareTo)
                .orElseThrow();
        LocalDate operationsEnd = Arrays.stream(operations)
                .map(BalanceInfo::getTo)
                .max(LocalDate::compareTo)
                .orElse(operationsStart);

        LocalDate start = options.startDate().orElse(operationsStart);
        LocalDate end = options.endDate().orElse(operationsEnd);
        if (end.isBefore(start)) {
            throw new IllegalArgumentException(String.format("End date %s is before start date %s", end, start));
        }

        ExchangeRate[] rates = retrieveRates(start, end);
        if (rates.length == 0) {
            log.warn("No exchange rates retrieved for period {} - {}", start, end);
            return;
        }
        log.info("{} exchange rates loaded", rates.length);

        generateDollarList(operations, rates, start, end);
    }

    private void generateDollarList(BalanceInfo[] operations, ExchangeRate[] rates, LocalDate start, LocalDate end) {

        int currentOperationIndex = 0;
        BalanceInfo currentOperation = operations[currentOperationIndex];

        double max = 0.0;
        LocalDate maxDate = null;

        NavigableMap<LocalDate, Double> ratesByDate = buildRatesByDate(rates);

        for (LocalDate currentDate = start; !currentDate.isAfter(end); currentDate = currentDate.plusDays(1)) {
            while (currentDate.isAfter(currentOperation.getTo()) && currentOperationIndex < operations.length - 1) {
                currentOperation = operations[++currentOperationIndex];
                log.info("Switched to operation active from {} to {}", currentOperation.getFrom(), currentOperation.getTo());
            }

            Double currentRate = resolveRate(ratesByDate, currentDate);
            if (currentRate == null) {
                log.warn("Skipping {} because no exchange rate is available", currentDate);
                continue;
            }

            double currentUsd = currentOperation.getIn() / currentRate;

            log.info("Date: {} RUB: {} USD: {} Rate: {}", currentDate, currentOperation.getIn(),
                    String.format(Locale.US, "%.2f", currentUsd), currentRate);

            if (max < currentUsd) {
                max = currentUsd;
                maxDate = currentDate;
            }

        }

        if (maxDate != null) {
            log.info("Max USD: {} at {}", String.format(Locale.US, "%.2f", max), maxDate);
        } else {
            log.warn("Unable to compute maximum USD balance - no usable days in the selected interval");
        }

    }

    private NavigableMap<LocalDate, Double> buildRatesByDate(ExchangeRate[] rates) {
        NavigableMap<LocalDate, Double> byDate = new TreeMap<>();
        for (ExchangeRate rate : rates) {
            LocalDate date = LocalDate.parse(rate.getExchangedate());
            byDate.put(date, rate.getRate());
        }
        return byDate;
    }

    private Double resolveRate(NavigableMap<LocalDate, Double> rates, LocalDate date) {
        Double direct = rates.get(date);
        if (direct != null) {
            return direct;
        }
        var floor = rates.floorEntry(date);
        return floor != null ? floor.getValue() : null;
    }

    private ExchangeRate[] retrieveRates(LocalDate start, LocalDate end) {
        return new CBRExchangeRate().fetchRange(start, end);
    }

    private BalanceInfo[] loadOperations(CliOptions options) throws IOException, URISyntaxException {
        List<Path> csvFiles = resolveCsvSources(options);

        return csvFiles.stream()
                .filter(Files::isRegularFile)
                .flatMap(this::lines)
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .map(this::parseOperation)
                .sorted()
                .toArray(BalanceInfo[]::new);
    }

    private List<Path> resolveCsvSources(CliOptions options) throws IOException, URISyntaxException {
        Optional<String> userDefinedCsv = options.csvPath();
        if (userDefinedCsv.isPresent()) {
            Path userPath = Paths.get(userDefinedCsv.get()).toAbsolutePath();
            if (!Files.exists(userPath)) {
                throw new IllegalArgumentException("CSV path does not exist: " + userPath);
            }
            if (Files.isRegularFile(userPath)) {
                return List.of(userPath);
            }
            try (Stream<Path> paths = Files.walk(userPath)) {
                return paths
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                        .sorted()
                        .toList();
            }
        }

        URL resource = getClass().getClassLoader().getResource(DEFAULT_RESOURCE_DIR);
        if (resource == null) {
            throw new IllegalStateException("Unable to locate CSV resources under classpath:/csv. Provide --csv <path>.");
        }

        try (Stream<Path> paths = Files.walk(Paths.get(resource.toURI()))) {
            return paths
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                    .sorted()
                    .toList();
        }
    }

    private BalanceInfo parseOperation(String line) {
        String[] fields = line.split(";");
        if (fields.length <= 9) {
            throw new IllegalArgumentException("Unexpected CSV format with fewer than 10 columns: " + line);
        }

        return BalanceInfo.builder()
                .from(parseDate(fields[0]))
                .to(parseDate(fields[1]))
                .in(parseDecimal(fields[5]))
                .out(parseDecimal(fields[9]))
                .build();
    }

    private double parseDecimal(String value) {
        return Double.parseDouble(value.replace(',', '.').trim());
    }

    @SneakyThrows
    private Stream<String> lines(Path file) {
        return Files.lines(file).skip(1);
    }

    private LocalDate parseDate(String dateString) {
        return LocalDate.parse(dateString, dotDateFormat);
    }

    private record CliOptions(Optional<String> csvPath, Optional<LocalDate> startDate, Optional<LocalDate> endDate) {

        private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

        static CliOptions parse(String[] args) {
            Optional<String> csv = Optional.empty();
            Optional<LocalDate> start = Optional.empty();
            Optional<LocalDate> end = Optional.empty();

            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                case "--csv" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--csv option requires a path");
                    }
                    csv = Optional.of(args[++i]);
                }
                case "--start" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--start option requires a date");
                    }
                    start = Optional.of(LocalDate.parse(args[++i], ISO_DATE));
                }
                case "--end" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--end option requires a date");
                    }
                    end = Optional.of(LocalDate.parse(args[++i], ISO_DATE));
                }
                case "--help", "-h" -> printUsageAndExit();
                default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
                }
            }

            return new CliOptions(csv, start, end);
        }

        private static void printUsageAndExit() {
            System.out.println("""
                    Usage: DailyDollarBalanceProducer [--csv <path>] [--start yyyy-MM-dd] [--end yyyy-MM-dd]
                      --csv   Path to a CSV file or directory with CSV files.
                      --start Optional start date override (inclusive).
                      --end   Optional end date override (inclusive).
                    """);
            System.exit(0);
        }
    }
}
