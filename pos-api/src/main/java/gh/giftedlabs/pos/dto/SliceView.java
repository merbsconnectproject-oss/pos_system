package gh.giftedlabs.pos.dto;

import org.springframework.data.domain.Slice;

import java.util.List;

/**
 * One page of a list, in a shape this API owns.
 *
 * <p>Spring Data's own page objects serialised fine but with a warning that
 * their JSON may change between versions — and a client paging through the
 * catalogue reads {@code content} and {@code last}. Those, and the few fields
 * beside them, are fixed here.
 */
public record SliceView<T>(
        List<T> content,
        int number,
        int size,
        int numberOfElements,
        boolean first,
        boolean last,
        boolean empty) {

    public static <T> SliceView<T> of(Slice<T> slice) {
        return new SliceView<>(slice.getContent(), slice.getNumber(), slice.getSize(),
                slice.getNumberOfElements(), slice.isFirst(), slice.isLast(), slice.isEmpty());
    }
}
