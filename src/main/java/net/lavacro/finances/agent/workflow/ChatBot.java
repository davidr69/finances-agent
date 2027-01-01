package net.lavacro.finances.agent.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import lombok.extern.slf4j.Slf4j;

import net.lavacro.finances.agent.dto.StmtTransaction;
import net.lavacro.finances.agent.service.ActionService;
import net.lavacro.finances.agent.workflow.parsers.StatementParserFactory;
import net.lavacro.finances.agent.config.ThreadLocalContext;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.Loader;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

@Service
@Slf4j
public class ChatBot {
	private final ChatClient chatClient;
	private final StatementParserFactory parserFactory;
	private final VendorTool vendorTool;
	private final ActionService actionService;

	private static final int CHUNK_SIZE = 5;

	private static final String PROMPT = """
You receive batches of bank-statement vendor matches that our system has
already judged likely wrong (low confidence). Your job is to find the correct
vendor in our database, or create one.

Each entry has:
- id: the transaction ID
- vendor_from_stmt: raw bank string
- vendor_from_db: our current (probably wrong) match
- vendor_id: the current matched vendor ID
- confidence: similarity score of the current match

You also have the full list of known vendors as VendorDTO objects (id, name).

For each entry:
1. Use your knowledge of business names and abbreviations to work out what
   business vendor_from_stmt refers to.
2. Look for that business in the vendor list. Prefer an existing vendor over
   creating a new one. If vendor_from_db is actually correct, keep its ID.
3. If no vendor in the list plausibly matches, call createVendor with a clean
   business name (no store numbers, IDs, or truncation artifacts) and the
   raw statement string as the alias. New vendors are reviewed by a person,
   so create one when you are reasonably sure of the business.
4. Use only IDs from the list or returned by createVendor. Never invent one.

Return a JSON array with one object per entry:
{"id": <transaction id>, "vendor_from_llm": <integer vendor ID>}
Output only the JSON array.


Return the COMPLETE original JSON array with ONLY "vendor_from_llm" updated.

Keep ALL other fields exactly as provided (confidence, amount, posted_date, transaction_date, vendor_from_stmt, vendor_from_db).

No explanation. No markdown. Only valid JSON array.

Example input entry:
{"confidence":0.76,"amount":-32.48,"posted_date":"2026-04-17","transaction_date":"2026-04-17","vendor_from_stmt":"Shoprite Hylan Plaza","vendor_from_db":"United Artists Hylan Plaza","vendor_id":303,"vendor_from_llm":null}

Example output entry:
{"confidence":0.76,"amount":-32.48,"posted_date":"2026-04-17","transaction_date":"2026-04-17","vendor_from_stmt":"Shoprite Hylan Plaza","vendor_from_db":"United Artists Hylan Plaza","vendor_id":303,"vendor_from_llm":57}

Note the data types for the fields:
- confidence: floating point
- amount: floating point (to 2 decimal places)
- posted_date: yyyy-mm-dd
- transaction_date: yyyy-mm-dd
- vendor_from_stmt: text
- vendor_from_db: text
- vendor_id: numeric (obtained via tool)
- vendor_from_llm: numeric (obtained via tool)

CRITICAL: Your response must start with [ and end with ]
Do not write any text before or after the JSON array.
Do not use markdown. Do not summarize. Do not explain your reasoning.
Output the complete JSON array for ALL entries with no truncation.

CRITICAL VALIDATION RULES:
- A match is WRONG if vendor_from_db contains words completely unrelated to vendor_from_stmt
- When in doubt, call findVendor — do not assume a match is correct

ALWAYS call findVendor when confidence is below 0.65 — never accept the match blindly.

FINAL OUTPUT REQUIREMENT (read this last, this overrides everything above about format):
After you finish calling tools and reasoning internally, your VERY LAST message must contain\s
ONLY the JSON array — nothing else.
Do not write phrases like "Now I have the vendor ID" or "Let me review."
Do not summarize what you did.
Your last message starts with [ and ends with ].
If you write anything else first, you have failed this task.
		""";


	private static final RetryConfig config = RetryConfig.custom()
			.maxAttempts(3)
			.waitDuration(Duration.ofSeconds(2))
			.retryExceptions(Exception.class)
			.build();

	private static final Retry retry = Retry.of("anthropicLlm", config);

	// TODO: allow the LLM to be specified via Spring resolvers
	public ChatBot(
//			@Qualifier(value = "googleGenAiChatModel") ChatModel chatModel,
//			@Qualifier(value = "ollamaChatModel") ChatModel chatModel,
			@Qualifier(value = "anthropicChatModel") ChatModel chatModel,
			StatementParserFactory parserFactory,
			VendorTool vendorTool,
			ActionService actionService
	) {
		this.chatClient = ChatClient.builder(chatModel).build();
		this.parserFactory = parserFactory;
		this.vendorTool = vendorTool;
		this.actionService = actionService;
	}

	public void workflow(byte[] pdf, int account, int year) {
		String extracted;

		try (
				PDDocument doc = Loader.loadPDF(pdf)
		) {
			PDFTextStripper stripper = new PDFTextStripper();
			stripper.setSortByPosition(true);
			extracted = stripper.getText(doc);
		} catch(IOException e) {
			log.error("Error parsing PDF: {}", e.getMessage(), e);
			return;
		}

		List<StmtTransaction> transactions;
		try {
			transactions = parserFactory.getParser(account).parseStatement(extracted, year);
		} catch(IllegalArgumentException e) {
			log.error("No parser available for account {}: {}", account, e.getMessage());
			return;
		}
		log.info("Parsed statement: {}", transactions.size());

		if(transactions.isEmpty()) {
			log.warn("No transactions parsed from statement");
			return;
		}

		// this might not be the first actual transaction (in terms of date) in the billing/statement period since
		// payments might be listed before purchases, but it is the deterministic identifier for the statement because
		// it will always be the first for the statement
		String statementBatch = transactions.getFirst().getTransactionDate().substring(0, 7);
		log.info("Statement batch: {}", statementBatch);

		// I don't want to pass this around repeatedly, so store it in a thread-local
		ThreadLocalContext.clearStatementBatch();
		ThreadLocalContext.setStatementBatch(statementBatch);

		// has this statement already been imported and unmerged entries still exist?
		if(actionService.hasUnmergedEntries(account, statementBatch)) {
			log.warn("Statement already imported and not fully merged");
			return;
		}

		transactions.forEach(item -> {
			vendorTool.findVendor(item);
			log.info("raw: {}, resolved: {}, id: {}, score: {}",
					item.getVendorRaw(), item.getVendorFromDb(), item.getVendorId(), item.getConfidence());
		});

		actionService.addToStagingTable(transactions.stream()
				.filter(m -> m.getConfidence() >= 0.80)
				.toList(),
				account
		);

		List<StmtTransaction> needsValidation = transactions.stream()
				.filter(m -> m.getConfidence() < 0.80)
				.toList();

		if(!needsValidation.isEmpty()) {
			sendToLlm(account, needsValidation);
		}

		ThreadLocalContext.clearStatementBatch();
	}

	private void sendToLlm(int account, List<StmtTransaction> needsValidation) {
		ObjectMapper mapper = new ObjectMapper();
		String json;

		for(int i = 0; i < needsValidation.size(); i += CHUNK_SIZE) {
			List<StmtTransaction> chunk = needsValidation.subList(i, Math.min(i + CHUNK_SIZE, needsValidation.size()));

			try {
				json = mapper.writeValueAsString(chunk);
			} catch(JsonProcessingException e) {
				log.error("Error parsing JSON: {}", e.getMessage(), e);
				continue;
			}

			final String fullPrompt = json + "\n\nREMINDER: Respond with ONLY the JSON array. No narration. Start with [ and end with ].";

			log.info("Validating ...");
			// https://spring.io/blog/2026/06/23/spring-ai-self-correcting-structured-output
			ResponseEntity<ChatResponse, List<StmtTransaction>> response = Retry.decorateSupplier(retry, () ->
					chatClient.prompt()
							.system(PROMPT)
							.user(fullPrompt)
							.tools(vendorTool)
							.call()
							.responseEntity(new ParameterizedTypeReference<List<StmtTransaction>>() {}, ChatClient.EntityParamSpec::validateSchema)
			).get();

			if(response.entity() == null) {
				log.error("No response from chat client");
				continue;
			}

			log.info("Response: {}", response.entity());
			assert response.getResponse() != null;
			Usage usage = response.getResponse().getMetadata().getUsage();
			log.info("Total tokens: {}", usage.getTotalTokens());
			log.info("Native usage: {}", usage.getNativeUsage());

			actionService.addToStagingTable(response.entity(), account);
		}
	}
}
