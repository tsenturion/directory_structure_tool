# GitFlic и SourceCraft присылают завершающий LF в пакетах shallow и unshallow.
set(packet_source "${git2_SOURCE_DIR}/src/libgit2/transports/smart_pkt.c")
set(before [[
	if (len != oid_hexsize)
		goto out_err;

	git_oid__fromstr(&pkt->oid, line, data->oid_type);
	line += oid_hexsize + 1;
	len -= oid_hexsize + 1;
]])
set(after [[
	if (len == oid_hexsize + 1 && line[len - 1] == '\n')
		len--;
	if (len != oid_hexsize || git_oid__fromstr(&pkt->oid, line, data->oid_type) < 0)
		goto out_err;
]])
file(READ "${packet_source}" original_packets)
string(REPLACE "${before}" "${after}" updated_packets "${original_packets}")
if(NOT updated_packets STREQUAL original_packets)
    file(WRITE "${packet_source}" "${updated_packets}")
else()
    string(FIND "${original_packets}" "${after}" patch_position)
    if(patch_position EQUAL -1)
        message(FATAL_ERROR "Проверьте исправление пакетов shallow после обновления libgit2")
    endif()
endif()
