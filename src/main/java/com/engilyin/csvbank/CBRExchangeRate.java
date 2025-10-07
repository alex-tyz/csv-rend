package com.engilyin.csvbank;

import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class CBRExchangeRate {

    private static final String USD_CURRENCY_CODE = "R01235";
    private static final DateTimeFormatter REQUEST_DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.US);
    private static final DateTimeFormatter RESPONSE_DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.US);
    private static final int MAX_RANGE_DAYS = 365;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .build();

    public static void main(String[] args) {
        var exchange = new CBRExchangeRate();
        LocalDate end = LocalDate.now();
        LocalDate start = end.minusDays(30);
        exchange.fetchRange(start, end);
    }

    public ExchangeRate[] fetchRange(LocalDate start, LocalDate end) {
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("End date must not precede start date");
        }

        Map<LocalDate, ExchangeRate> ratesByDate = new TreeMap<>();

        for (LocalDate chunkStart = start; !chunkStart.isAfter(end); chunkStart = chunkStart.plusDays(MAX_RANGE_DAYS)) {
            LocalDate chunkEnd = chunkStart.plusDays(MAX_RANGE_DAYS - 1);
            if (chunkEnd.isAfter(end)) {
                chunkEnd = end;
            }

            ExchangeRate[] chunk = retrieve(chunkStart, chunkEnd);
            if (chunk.length == 0) {
                log.warn("CBR returned no exchange rates for {} - {}", chunkStart, chunkEnd);
            }
            for (ExchangeRate rate : chunk) {
                LocalDate rateDate = LocalDate.parse(rate.getExchangedate());
                ratesByDate.put(rateDate, rate);
            }
            if (chunkEnd.equals(end)) {
                break;
            }
        }

        return ratesByDate.values().toArray(new ExchangeRate[0]);
    }

    @SneakyThrows
    private ExchangeRate[] retrieve(LocalDate start, LocalDate end) {
        String url = String.format(
                Locale.US,
                "https://www.cbr.ru/scripts/XML_dynamic.asp?date_req1=%s&date_req2=%s&VAL_NM_RQ=%s",
                REQUEST_DATE.format(start), REQUEST_DATE.format(end), USD_CURRENCY_CODE);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .version(HttpClient.Version.HTTP_2)
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw new IllegalStateException(
                    String.format("CBR API responded with status %d for range %s - %s",
                            response.statusCode(), start, end));
        }

        return parseResponse(response.body());
    }

    @SneakyThrows
    private ExchangeRate[] parseResponse(String xmlBody) {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setExpandEntityReferences(false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        Document document = builder.parse(new InputSource(new StringReader(xmlBody)));
        NodeList records = document.getElementsByTagName("Record");

        List<ExchangeRate> result = new ArrayList<>();
        for (int i = 0; i < records.getLength(); i++) {
            Element element = (Element) records.item(i);
            String dateAttr = element.getAttribute("Date");
            if (dateAttr == null || dateAttr.isBlank()) {
                continue;
            }
            LocalDate date = LocalDate.parse(dateAttr, RESPONSE_DATE);

            int nominal = parseNominal(element);
            double value = parseValue(element);
            double rate = nominal == 0 ? 0 : value / nominal;
            if (rate <= 0) {
                log.warn("Skipping rate {} with non-positive value {}", date, rate);
                continue;
            }

            result.add(ExchangeRate.builder()
                    .exchangedate(date.toString())
                    .rate(rate)
                    .build());
        }

        return result.toArray(new ExchangeRate[0]);
    }

    private int parseNominal(Element element) {
        String text = extractFirst(element, "Nominal");
        if (text == null || text.isBlank()) {
            return 1;
        }
        return Integer.parseInt(text.trim());
    }

    private double parseValue(Element element) {
        String text = extractFirst(element, "Value");
        if (text == null || text.isBlank()) {
            return 0.0;
        }
        return Double.parseDouble(text.replace(',', '.').trim());
    }

    private String extractFirst(Element element, String tagName) {
        NodeList nodes = element.getElementsByTagName(tagName);
        if (nodes.getLength() == 0) {
            return null;
        }
        return nodes.item(0).getTextContent();
    }
}
