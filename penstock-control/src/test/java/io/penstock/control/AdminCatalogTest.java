package io.penstock.control;

import static io.penstock.common.chat.Protocol.ANTHROPIC;
import static io.penstock.common.chat.Protocol.OPENAI;
import static io.penstock.common.error.GatewayErrorCode.INVALID_REQUEST;
import static io.penstock.control.AdminAccessFilter.BASE;
import static org.assertj.core.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import io.penstock.common.error.GatewayException;
import io.penstock.control.AdminCatalog.ChannelSpec;
import io.penstock.control.AdminCatalog.ModelSpec;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class AdminCatalogTest {
    private static final ModelSpec FIRST = new ModelSpec("a/b.模型", 128, List.of(
            new ChannelSpec("z", OPENAI), new ChannelSpec("a", ANTHROPIC)));
    private static final ModelSpec LAST = new ModelSpec("b", 512, List.of(new ChannelSpec("a", OPENAI)));
    private final AdminCatalog catalog = new AdminCatalog(List.of(LAST, FIRST));
    private final AdminCatalogController controller = new AdminCatalogController(catalog);

    private static MockServerWebExchange request(String path) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(BASE + path));
        exchange.getResponse().getHeaders().set("x-request-id", UUID.randomUUID().toString());
        return exchange;
    }

    @Test void immutableAndStableAcrossReordering() {
        var source = new ArrayList<>(List.of(FIRST, LAST));
        var reordered = new AdminCatalog(source);
        source.clear();
        var query = request("/channels").getRequest().getQueryParams();
        var page = catalog.channels(query);
        assertThat(page).isEqualTo(reordered.channels(query));
        assertThat(page.items()).extracting(AdminCatalog.Channel::channelId).containsExactly("a", "z", "a");
        assertThat(page.items()).extracting(AdminCatalog.Channel::id).doesNotHaveDuplicates();
        assertThatThrownBy(page.items()::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(catalog.models(query)).isEqualTo(reordered.models(query));
        assertThat(catalog.models(query).items()).extracting(AdminCatalog.LogicalModel::name).containsExactly(FIRST.name(), LAST.name());
        assertThat(new AdminCatalog(List.of()).models(query).items()).isEmpty();
    }

    @Test void filterBeforePaginationAndRoundTripIds() {
        var page = controller.models(request("/logical-models?name=a&size=1")).data();
        assertThat(page.total()).isOne();
        assertThat(page.page()).isOne();
        var model = page.items().getFirst();
        assertThat(model.id()).matches("[A-Za-z0-9_-]+");
        assertThat(model.channelCount()).isEqualTo(2);
        assertThat(controller.model(model.id(), request("/logical-models/" + model.id())).data()).isEqualTo(model);
        var channels = controller.channels(request("/channels?logicalModelId=" + model.id() + "&protocol=OPENAI")).data();
        assertThat(channels.size()).isEqualTo(20);
        assertThat(channels.total()).isOne();
        var channel = channels.items().getFirst();
        assertThat(channel.channelId()).isEqualTo("z");
        assertThat(controller.channel(channel.id(), request("/channels/" + channel.id())).data()).isEqualTo(channel);
        var second = controller.channels(request("/channels?protocol=OPENAI&page=2&size=1")).data();
        assertThat(second.total()).isEqualTo(2);
        assertThat(second.items().getFirst().logicalModelName()).isEqualTo(LAST.name());
        assertThat(controller.models(request("/logical-models?page=2147483647&size=100")).data().items()).isEmpty();
        assertThatThrownBy(() -> catalog.model("missing")).isInstanceOf(AdminCatalog.NotFound.class);
        assertThatThrownBy(() -> catalog.channel("a")).isInstanceOf(AdminCatalog.NotFound.class);
        var exchange = request("/channels/missing");
        assertThat(controller.missing(exchange).code()).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test void rejectInvalidOrAmbiguousInput() {
        for (String query : List.of("page", "page=", "size=0", "size=-1", "size=101", "size=2&size=3", "page=2147483648",
                "page=00001", "page=1.5", "page=99999999999", "protocol=other", "logicalModelId=a.b", "role=ADMIN")) {
            assertThatThrownBy(() -> controller.channels(request("/channels?" + query)))
                    .isInstanceOfSatisfying(GatewayException.class, error -> assertThat(error.code()).isEqualTo(INVALID_REQUEST));
        }
        assertThatThrownBy(() -> controller.models(request("/logical-models?name=" + "a".repeat(129)))).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> controller.channel("x", request("/channels/x?page=1"))).isInstanceOf(GatewayException.class);
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminCatalog(List.of(FIRST, FIRST)));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminCatalog(Collections.nCopies(129, FIRST)));
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminCatalog(List.of(new ModelSpec("m", 1, Collections.nCopies(2, FIRST.channels().getFirst())))));
    }

    @Test void onlyExplicitGetOperationsForGlobalAdmins() {
        controller.authorize(new AdminIdentity("admin", AdminIdentity.Role.ADMIN, null));
        assertThatThrownBy(() -> controller.authorize(new AdminIdentity("owner", AdminIdentity.Role.TENANT_OWNER, UUID.randomUUID())))
                .isInstanceOf(GatewayException.class);
        for (String path : List.of("/logical-models", "/logical-models/a", "/channels", "/channels/a.b")) {
            assertThat(controller.matches(HttpMethod.GET, BASE + path)).isTrue();
            assertThat(controller.operation(BASE + path)).matches("(LIST|GET)_[A-Z_]+");
            assertThat(controller.matches(HttpMethod.HEAD, BASE + path)).isFalse();
            assertThat(controller.matches(HttpMethod.POST, BASE + path)).isFalse();
        }
        for (String path : List.of("/channels/", "/channels/a/test", "/logical-models/x/preview", "/channels/x;v=1", "/channelsX")) {
            assertThat(controller.matches(HttpMethod.GET, BASE + path)).isFalse();
        }
    }
}
